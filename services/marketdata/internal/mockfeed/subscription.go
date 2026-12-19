package mockfeed

import (
	"bytes"
	"encoding/json"
	"io"
	"time"

	"github.com/gorilla/websocket"
	md "unitrading/marketdata"
)

const maxSubscriptions = 32

type instrument struct{ feed, symbol string }

type subscription struct {
	key     instrument
	candles *md.CandleEncoder // nil for ticks
}

type command struct {
	Timeframe string `json:"timeframe,omitempty"`
	width     int64
	Op        string `json:"op"`
	ID        uint16 `json:"id"`
	Broker    string `json:"broker,omitempty"`
	Feed      string `json:"feed,omitempty"`
	Symbol    string `json:"symbol,omitempty"`
	Channel   string `json:"channel,omitempty"`
}

type reply struct {
	command
	Error         string      `json:"error,omitempty"`
	Session       string      `json:"session,omitempty"`
	TickSize      string      `json:"tickSize,omitempty"`
	HistoryPrefix *historyBar `json:"historyPrefix,omitempty"`
	HistoryEndMs  int64       `json:"historyEndMs,omitempty"`
	MaxLimit      int         `json:"maxLimit,omitempty"`
	MaxHistory    int         `json:"maxHistory,omitempty"`
	HistoryCursor string      `json:"historyCursor,omitempty"`
	Mock          bool        `json:"mock"`
}

func (s *Server) control(p *peer, kind int, data []byte) {
	var c command
	d := json.NewDecoder(bytes.NewReader(data))
	d.DisallowUnknownFields()
	var result reply
	if kind != websocket.TextMessage || d.Decode(&c) != nil || d.Decode(new(any)) != io.EOF || c.ID == 0 {
		result.Error = "invalid_command"
	} else {
		result = s.apply(p, c)
	}
	if result.Error != "" {
		result.command = command{Op: "error", ID: c.ID}
	}
	result.Mock = true
	payload, _ := json.Marshal(result)
	s.enqueue(p, message{websocket.TextMessage, payload})
}

func (s *Server) apply(p *peer, c command) reply {
	_, exists := p.subs[c.ID]
	switch c.Op {
	case "unsubscribe":
		if !exists {
			return reply{Error: "unknown_id"}
		}
		delete(p.subs, c.ID)
		return reply{command: command{Op: "unsubscribed", ID: c.ID}}
	case "subscribe":
		if exists {
			return reply{Error: "id_in_use"}
		}
		if len(p.subs) >= maxSubscriptions {
			return reply{Error: "subscription_limit"}
		}
	default:
		return reply{Error: "invalid_command"}
	}

	if problem := c.resolve(p.allowed); problem != "" {
		return reply{Error: problem}
	}
	sub := subscription{key: instrument{c.Feed, c.Symbol}}
	if c.Channel == "bars" {
		sub.candles = md.NewCandleEncoder(c.ID)
	}
	p.subs[c.ID] = sub
	c.Op = "subscribed"
	end := s.historyEnd / c.period()
	result := reply{command: c, Session: s.session, TickSize: "0.25", HistoryCursor: s.cursor(c, end)}
	// Seed a larger in-progress bar with only completed seconds. The
	// first live second already includes its own partial volume.
	if c.Channel == "bars" {
		start := end * c.period()
		quota := s.quota(c.width / int64(time.Second))
		result.HistoryEndMs = start / int64(time.Millisecond)
		result.MaxLimit = quota.page
		result.MaxHistory = quota.depth
		until := s.historyEnd - s.historyEnd%int64(time.Second)
		if start < until {
			b := newGenerator(sub.key).aggregate(start, until)
			result.HistoryPrefix = &b
		}
	}
	return result
}

// The same feed selection and authorization rules apply to HTTPS and WSS.
func (c *command) resolve(allowed map[string]bool) string {
	// Traders Launch (Hyperprop) uses the user's explicitly selected chart
	// feed. Never use the trading broker to infer or expand feed permission.
	switch c.Broker {
	case "rim", "tdv":
		if c.Feed == "" {
			c.Feed = c.Broker
		}
		if c.Feed != c.Broker {
			return "invalid_feed"
		}
	case "tl":
		if c.Feed != "rim" && c.Feed != "tdv" {
			return "invalid_feed"
		}
	default:
		return "invalid_broker"
	}
	if !allowed[c.Feed] {
		return "forbidden_feed"
	}
	if _, ok := baseTicks[c.Symbol]; !ok {
		return "invalid_symbol"
	}
	if c.Channel != "bars" && c.Channel != "ticks" {
		return "invalid_channel"
	}
	if !c.normalizePeriod() {
		return "invalid_timeframe"
	}
	return ""
}

func (s *Server) publish(batches map[instrument]md.Batch) {
	s.mu.Lock()
	defer s.mu.Unlock()
	// Mock sources advance together. Freeze the history boundary before
	// another subscriber can join, including when no client is connected.
	for _, b := range batches {
		if len(b.Trades) > 0 {
			s.historyEnd = b.StartNanos + int64(md.BatchWidth)
			break
		}
	}
	for p := range s.clients {
		for id, sub := range p.subs {
			b, ok := batches[sub.key]
			if !ok || len(b.Trades) == 0 {
				continue
			}
			var payload []byte
			var err error
			if sub.candles != nil {
				payload, err = sub.candles.Encode(b, false)
			} else {
				payload, err = md.EncodeTrades(id, b)
			}
			if err != nil {
				s.remove(p, websocket.CloseInternalServerErr)
				break
			}
			s.enqueue(p, message{websocket.BinaryMessage, payload})
			if _, active := s.clients[p]; !active {
				break
			}
		}
	}
}
