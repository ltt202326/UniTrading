package mockfeed

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"net/http"
	"reflect"
	"strconv"
	"strings"
	"testing"
	"time"
)

const ticksQuery = "broker=rim&symbol=NQ&channel=ticks"
const barsQuery = "broker=tl&feed=rim&symbol=NQ&channel=bars"

func (f *fixture) fetch(t *testing.T, query, credential string, status int, problem string) historyPage {
	t.Helper()
	client := &http.Client{Transport: &http.Transport{TLSClientConfig: f.dialer.TLSClientConfig}, Timeout: 5 * time.Second}
	defer client.CloseIdleConnections()
	req, err := http.NewRequest("GET", "https"+strings.TrimPrefix(f.url, "wss")+"/history?"+query, nil)
	if err != nil {
		t.Fatal(err)
	}
	if credential != "" {
		req.Header.Set("Authorization", "Bearer "+credential)
	}
	resp, err := client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != status {
		t.Fatalf("%s: got %d want %d", query, resp.StatusCode, status)
	}
	var body struct {
		historyPage
		Error string `json:"error"`
	}
	if status != 401 {
		if err := json.NewDecoder(resp.Body).Decode(&body); err != nil {
			t.Fatal(err)
		}
		if body.Error != problem {
			t.Fatalf("unexpected error %q (wanted %q)", body.Error, problem)
		}
	}
	if status == 200 && (!resp.Uncompressed || !body.Mock || body.Count != len(body.Ticks)+len(body.Bars) || body.Count > body.MaxLimit) {
		t.Fatalf("invalid response size or metadata: %d", body.Count)
	}
	return body.historyPage
}

func TestHistoryQuotas(t *testing.T) {
	f := setup(t, token)
	for q, cap := range map[string]int{barsQuery: MaxBars, ticksQuery: MaxTicks} {
		p := f.fetch(t, q, token, 200, "")
		if p.Count != cap || p.MaxLimit != cap || p.NextCursor == "" {
			t.Fatal("missing default limit or cursor")
		}
		for _, n := range []string{"-1", "0", "1.5", "999999999999999999999", strconv.Itoa(cap + 1)} {
			bad := f.fetch(t, q+"&limit="+n, token, 400, "invalid_limit")
			if bad.MaxLimit != cap || bad.Count != 0 {
				t.Fatal("missing maximum or leaked rows")
			}
		}
	}
	for _, extra := range []string{"&limit=1&limit=2", "&limit=", "&all=true", "&token=test", "&cursor="} {
		f.fetch(t, ticksQuery+extra, token, 400, "invalid_query")
	}
	if _, err := NewWithLimits(token, "", HistoryLimits{Bars: MaxBars, Ticks: MaxTicks + 1}); err == nil {
		t.Fatal("accepted unsafe cap")
	}
	if _, err := NewWithLimits(token, "", HistoryLimits{Bars: 0, Ticks: 1}); err == nil {
		t.Fatal("accepted zero cap")
	}
}

func TestHistoryCustomLimitsAndAccess(t *testing.T) {
	f := setupWithLimits(t, strings.Repeat("b", 32), HistoryLimits{Bars: 3, Ticks: 7})
	f.fetch(t, ticksQuery, "", 401, "")
	f.fetch(t, ticksQuery, "wrong", 401, "")
	f.fetch(t, "broker=tl&symbol=NQ&channel=ticks", token, 400, "invalid_feed")
	f.fetch(t, "broker=tl&feed=tdv&symbol=NQ&channel=ticks", token, 403, "forbidden_feed")
	f.fetch(t, "broker=tdv&symbol=NQ&channel=bars", token, 403, "forbidden_feed")
	f.fetch(t, ticksQuery+"&limit=8", token, 400, "invalid_limit")
	f.fetch(t, barsQuery+"&limit=4", token, 400, "invalid_limit")
	if f.fetch(t, ticksQuery, token, 200, "").Count != 7 || f.fetch(t, barsQuery, token, 200, "").Count != 3 {
		t.Fatal("custom limits ignored")
	}
	for i := 0; i < cap(f.historySlots); i++ {
		f.historySlots <- struct{}{}
	}
	f.fetch(t, ticksQuery, token, 503, "history_busy")
	// History capacity cannot consume any WSS connection slots.
	c := f.connect(t)
	request(t, c, `{"op":"subscribe","id":1,"broker":"rim","symbol":"NQ","channel":"ticks"}`, "subscribed", "")
}

func TestHistoryPagingAndRouting(t *testing.T) {
	f := setup(t, token)
	p := f.fetch(t, ticksQuery+"&limit=3", token, 200, "")
	tl := f.fetch(t, "broker=tl&feed=rim&symbol=NQ&channel=ticks&limit=3", token, 200, "")
	if !reflect.DeepEqual(p, tl) {
		t.Fatal("TL does not match selected feed")
	}
	tdv := f.fetch(t, "broker=tl&feed=tdv&symbol=NQ&channel=ticks&limit=3", token, 200, "")
	if tdv.Ticks[0].PriceTicks == p.Ticks[0].PriceTicks {
		t.Fatal("source data leaked")
	}
	for _, q := range []string{barsQuery, "broker=tdv&symbol=NQ&channel=ticks", "broker=rim&symbol=ES&channel=ticks"} {
		f.fetch(t, q+"&cursor="+p.NextCursor, token, 400, "invalid_cursor")
	}
	f.fetch(t, ticksQuery+"&cursor=bad", token, 400, "invalid_cursor")
	f.mu.Lock()
	f.historyEnd += int64(2 * time.Second)
	end := f.historyEnd / tradePeriod
	f.mu.Unlock()
	older := f.fetch(t, ticksQuery+"&limit=5&cursor="+p.NextCursor, token, 200, "")
	if older.Count != 5 || older.Ticks[4].Sequence+1 != p.Ticks[0].Sequence || older.Ticks[4].UnixNanos+tradePeriod != p.Ticks[0].UnixNanos {
		t.Fatal("overlap or gap")
	}
	c := command{Feed: "rim", Symbol: "NQ", Channel: "ticks"}
	oldest := end - int64(mockHistorySpan)/tradePeriod
	last := f.fetch(t, ticksQuery+"&limit=5&cursor="+f.cursor(c, oldest+1), token, 200, "")
	if last.Count != 1 || last.NextCursor != "" {
		t.Fatal("wrong end of history")
	}
	f.fetch(t, ticksQuery+"&cursor="+f.cursor(c, oldest-1), token, 410, "history_expired")
	f.fetch(t, ticksQuery+"&cursor="+f.cursor(c, end+1), token, 400, "invalid_cursor")
}

func TestHistoryLiveSeam(t *testing.T) {
	f := setup(t, token)
	// Start with just one window left before the candle closes.
	f.mu.Lock()
	f.historyEnd = int64(100*time.Second + 950*time.Millisecond)
	f.mu.Unlock()
	c := f.connect(t)
	tr := request(t, c, `{"op":"subscribe","id":1,"broker":"rim","symbol":"NQ","channel":"ticks"}`, "subscribed", "")
	br := request(t, c, `{"op":"subscribe","id":2,"broker":"tl","feed":"rim","symbol":"NQ","channel":"bars"}`, "subscribed", "")
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- f.Run(ctx) }()
	first := frames(t, c, 2)
	ticks := f.fetch(t, ticksQuery+"&limit=3&cursor="+tr.HistoryCursor, token, 200, "")
	bars := f.fetch(t, barsQuery+"&limit=2&cursor="+br.HistoryCursor, token, 200, "")
	cancel()
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	if ticks.Ticks[2].Sequence+1 != binary.BigEndian.Uint64(first[1][12:]) {
		t.Fatal("history and WSS ticks do not join")
	}
	if bars.Bars[1].StartNanos != int64(99*time.Second) || bars.Session != br.Session {
		t.Fatal("history includes a partial candle")
	}
	older := f.fetch(t, barsQuery+"&limit=3&cursor="+bars.NextCursor, token, 200, "")
	if older.Bars[2].StartNanos+int64(time.Second) != bars.Bars[0].StartNanos {
		t.Fatal("bar pagination gap")
	}
	latest := f.fetch(t, barsQuery+"&limit=10", token, 200, "")
	for _, b := range latest.Bars {
		if b.StartNanos != int64(100*time.Second) {
			continue
		}
		for i, value := range []uint64{uint64(b.Open), uint64(b.High), uint64(b.Low), uint64(b.Close), b.Volume} {
			if value != binary.BigEndian.Uint64(first[2][22+8*i:]) {
				t.Fatal("history and WSS OHLCV disagree")
			}
		}
		if b.Volume != 120 {
			t.Fatal("missing pre-start volume")
		}
		return
	}
	t.Fatal("completed live candle missing from history")
}

func TestCacheWindow(t *testing.T) {
	f := setupWithLimits(t, token, HistoryLimits{Bars: MaxBars, Ticks: MaxTicks, Periods: "1m:5:8"})
	c := f.connect(t)
	ack := request(t, c, `{"op":"subscribe","id":1,"broker":"tl","feed":"rim","symbol":"NQ","channel":"bars","timeframe":"1m"}`, "subscribed", "")
	if ack.MaxLimit != 5 || ack.MaxHistory != 8 || ack.HistoryEndMs <= 0 || ack.HistoryEndMs%60000 != 0 {
		t.Fatal(ack)
	}
	base := barsQuery + "&timeframe=1m&cursor=" + ack.HistoryCursor
	page := f.fetch(t, base+"&skip=2&limit=3", token, 200, "")
	if page.Count != 3 || page.Bars[0].StartNanos != (ack.HistoryEndMs-5*60000)*1000000 ||
		page.Bars[2].StartNanos != (ack.HistoryEndMs-3*60000)*1000000 {
		t.Fatal(page)
	}
	last := f.fetch(t, base+"&skip=7&limit=5", token, 200, "")
	if last.Count != 1 || last.NextCursor != "" {
		t.Fatal(last)
	}
	f.fetch(t, base+"&skip=9", token, 410, "history_expired")
	f.fetch(t, base+"&skip=-1", token, 400, "invalid_skip")
	f.fetch(t, barsQuery+"&skip=1", token, 400, "invalid_skip")
	f.fetch(t, ticksQuery+"&skip=1", token, 400, "invalid_skip")
}
