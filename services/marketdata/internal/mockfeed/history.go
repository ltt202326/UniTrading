package mockfeed

import (
	"compress/gzip"
	"context"
	"encoding/json"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	md "unitrading/marketdata"
)

const (
	MaxBars         = 1000
	MaxTicks        = 5000
	mockHistorySpan = 7 * 24 * time.Hour
)

type HistoryLimits struct {
	Bars, Ticks int
	Periods     string
}

type historyPage struct {
	Timeframe  string        `json:"timeframe,omitempty"`
	MaxHistory int           `json:"maxHistory,omitempty"`
	Mock       bool          `json:"mock"`
	Session    string        `json:"session"`
	Feed       string        `json:"feed"`
	Symbol     string        `json:"symbol"`
	Channel    string        `json:"channel"`
	TickSize   string        `json:"tickSize"`
	MaxLimit   int           `json:"maxLimit"`
	Count      int           `json:"count"`
	NextCursor string        `json:"nextCursor,omitempty"`
	Ticks      []historyTick `json:"ticks,omitempty"`
	Bars       []historyBar  `json:"bars,omitempty"`
}

// Preserve integer timestamps and sequence numbers across JSON clients.
type historyTick struct {
	Sequence   uint64  `json:"sequence,string"`
	UnixNanos  int64   `json:"unixNanos,string"`
	PriceTicks int64   `json:"priceTicks"`
	Quantity   uint64  `json:"quantity"`
	Side       md.Side `json:"side"`
}

type historyBar struct {
	StartNanos int64  `json:"startNanos,string"`
	Open       int64  `json:"open"`
	High       int64  `json:"high"`
	Low        int64  `json:"low"`
	Close      int64  `json:"close"`
	Volume     uint64 `json:"volume"`
}

func (c command) period() int64 {
	if c.Channel == "bars" {
		return c.width
	}
	return tradePeriod
}

// The cursor is a position, never an access grant. Reauthorize every page.
func (s *Server) cursor(c command, end int64) string {
	channel := c.Channel
	if channel == "bars" && c.width != int64(time.Second) {
		channel += "-" + strconv.FormatInt(c.width/int64(time.Second), 10) + "s"
	}
	return strings.Join([]string{s.session, c.Feed, c.Symbol, channel, strconv.FormatInt(end, 10)}, ".")
}

func (s *Server) serveHistory(w http.ResponseWriter, r *http.Request, allowed map[string]bool) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "private, no-store")
	w.Header().Set("Vary", "Accept-Encoding")
	fail := func(status int, code string, maxLimit int) {
		w.WriteHeader(status)
		json.NewEncoder(w).Encode(struct {
			Error    string `json:"error"`
			MaxLimit int    `json:"maxLimit,omitempty"`
		}{code, maxLimit})
	}
	if len(r.URL.RawQuery) > 1024 {
		fail(400, "invalid_query", 0)
		return
	}
	q, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil {
		fail(400, "invalid_query", 0)
		return
	}
	for key, values := range q {
		switch key {
		case "broker", "feed", "symbol", "channel", "timeframe", "limit", "cursor", "skip":
		default:
			fail(400, "invalid_query", 0)
			return
		}
		if len(values) != 1 || values[0] == "" {
			fail(400, "invalid_query", 0)
			return
		}
	}
	c := command{Timeframe: q.Get("timeframe"), Broker: q.Get("broker"), Feed: q.Get("feed"), Symbol: q.Get("symbol"), Channel: q.Get("channel")}
	if problem := c.resolve(allowed); problem != "" {
		status := http.StatusBadRequest
		if problem == "forbidden_feed" {
			status = http.StatusForbidden
		}
		fail(status, problem, 0)
		return
	}
	maxLimit := s.limits.Ticks
	depth := int64(mockHistorySpan) / tradePeriod
	var maxHistory int
	if c.Channel == "bars" {
		quota := s.quota(c.width / int64(time.Second))
		maxLimit, maxHistory = quota.page, quota.depth
		depth = int64(maxHistory)
	}
	limit := maxLimit
	if q.Has("limit") {
		limit, err = strconv.Atoi(q.Get("limit"))
		if err != nil || limit < 1 || limit > maxLimit {
			fail(400, "invalid_limit", maxLimit)
			return
		}
	}

	// Capture one boundary. No generation, encoding or I/O under the WSS lock.
	s.mu.Lock()
	watermark, closed := s.historyEnd, s.closed
	s.mu.Unlock()
	if closed {
		fail(503, "closed", 0)
		return
	}
	end := watermark / c.period()
	oldest := max(int64(0), end-depth)
	if cursor := q.Get("cursor"); cursor != "" {
		pos, err := strconv.ParseInt(cursor[strings.LastIndexByte(cursor, '.')+1:], 10, 64)
		if err != nil || pos < 0 || pos > end || cursor != s.cursor(c, pos) {
			fail(400, "invalid_cursor", 0)
			return
		}
		if pos < oldest {
			fail(410, "history_expired", 0)
			return
		}
		end = pos
	}
	// A cache hit at the newer edge can be skipped relative to the
	// subscription cursor. Always enforce depth against the live boundary.
	if q.Has("skip") {
		skip, err := strconv.ParseInt(q.Get("skip"), 10, 64)
		if err != nil || skip < 0 || c.Channel != "bars" || !q.Has("cursor") {
			fail(400, "invalid_skip", 0)
			return
		}
		if skip > end-oldest {
			fail(410, "history_expired", 0)
			return
		}
		end -= skip
	}
	start := max(oldest, end-int64(limit))
	select {
	case s.historySlots <- struct{}{}:
		defer func() { <-s.historySlots }()
	default:
		w.Header().Set("Retry-After", "1")
		fail(503, "history_busy", 0)
		return
	}
	page := historyPage{Timeframe: c.Timeframe, MaxHistory: maxHistory, Mock: true, Session: s.session, Feed: c.Feed, Symbol: c.Symbol, Channel: c.Channel, TickSize: "0.25", MaxLimit: maxLimit, Count: int(end - start)}
	if start > oldest {
		page.NextCursor = s.cursor(c, start)
	}
	if err := page.fill(r.Context(), start, end, c.period()); err != nil {
		if r.Context().Err() == nil {
			fail(500, "history_failed", 0)
		}
		return
	}
	http.NewResponseController(w).SetWriteDeadline(time.Now().Add(writeWait))
	for _, coding := range strings.Split(r.Header.Get("Accept-Encoding"), ",") {
		if strings.EqualFold(strings.TrimSpace(coding), "gzip") {
			w.Header().Set("Content-Encoding", "gzip")
			z, _ := gzip.NewWriterLevel(w, gzip.BestSpeed)
			defer z.Close()
			json.NewEncoder(z).Encode(page)
			return
		}
	}
	json.NewEncoder(w).Encode(page)
}

func (page *historyPage) fill(ctx context.Context, start, end, width int64) error {
	g := newGenerator(instrument{page.Feed, page.Symbol})
	if page.Channel == "ticks" {
		page.Ticks = make([]historyTick, 0, page.Count)
		for i := start; i < end; i++ {
			t := g.trade(i)
			page.Ticks = append(page.Ticks, historyTick{t.Seq, t.UnixNanos, t.PriceTicks, t.Quantity, t.Aggressor})
		}
	} else {
		page.Bars = make([]historyBar, 0, page.Count)
		for i := start; i < end; i++ {
			if ctx.Err() != nil {
				return ctx.Err()
			}
			page.Bars = append(page.Bars, g.aggregate(i*width, (i+1)*width))
		}
	}
	return nil
}

// Price and quantity in this synthetic source repeat every LCM(9,5)
// trades. Fold whole cycles in constant space even for multi-day bars.
// Only the mock generator has this property.
func (g *generator) aggregate(start, end int64) historyBar {
	const cycle = int64(45)
	first, last := start/tradePeriod, end/tradePeriod
	open := g.trade(first).PriceTicks
	b := historyBar{StartNanos: start, Open: open, High: open, Low: open, Close: g.trade(last - 1).PriceTicks}
	count := last - first
	for i := int64(0); i < min(count, cycle); i++ {
		t := g.trade(first + i)
		b.High = max(b.High, t.PriceTicks)
		b.Low = min(b.Low, t.PriceTicks)
		repeats := count / cycle
		if i < count%cycle {
			repeats++
		}
		b.Volume += t.Quantity * uint64(repeats)
	}
	return b
}
