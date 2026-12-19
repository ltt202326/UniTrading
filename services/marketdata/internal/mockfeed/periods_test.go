package mockfeed

import (
	"strconv"
	"testing"
	"time"

	md "unitrading/marketdata"
)

func TestHistoryTimeframes(t *testing.T) {
	f := setup(t, token)
	for _, frame := range []string{"1s", "5s", "10s", "15s", "30s", "1m", "2m", "3m", "5m", "10m", "15m", "30m", "45m", "1h", "2h", "3h", "4h", "6h", "8h", "12h", "1d", "37s", "90m", "366d"} {
		p := f.fetch(t, barsQuery+"&limit=2&timeframe="+frame, token, 200, "")
		width := parseSeconds(frame) * int64(time.Second)
		if p.Timeframe != frame || p.Count != 2 || len(p.Bars) != 2 || len(p.Ticks) != 0 ||
			p.Bars[0].StartNanos%width != 0 || p.Bars[1].StartNanos-p.Bars[0].StartNanos != width ||
			p.Bars[0].Volume != uint64(parseSeconds(frame)*120) {
			t.Fatalf("wrong bar data %s: %+v", frame, p)
		}
		f.fetch(t, barsQuery+"&timeframe="+frame+"&limit="+strconv.Itoa(p.MaxLimit+1), token, 400, "invalid_limit")
	}
	for _, raw := range []string{"-1m", "1", "0s", "1.5h", "1M", "367d", "999999999999999999999s"} {
		f.fetch(t, barsQuery+"&timeframe="+raw, token, 400, "invalid_timeframe")
	}
	f.fetch(t, ticksQuery+"&timeframe=1m", token, 400, "invalid_timeframe")
}

func TestTimeframeDepthAndPaging(t *testing.T) {
	f := setupWithLimits(t, token, HistoryLimits{Bars: MaxBars, Ticks: MaxTicks, Periods: "1m:3:5,5m:2:7"})
	first := f.fetch(t, barsQuery+"&timeframe=1m", token, 200, "")
	if first.MaxHistory != 5 || first.Count != 3 || first.NextCursor == "" {
		t.Fatal(first)
	}
	second := f.fetch(t, barsQuery+"&timeframe=60s&cursor="+first.NextCursor, token, 200, "")
	if second.Count != 2 || second.NextCursor != "" || second.Bars[1].StartNanos+int64(time.Minute) != first.Bars[0].StartNanos {
		t.Fatal(second)
	}
	f.fetch(t, barsQuery+"&timeframe=60s&limit=4", token, 400, "invalid_limit")
	f.fetch(t, barsQuery+"&timeframe=5m&cursor="+first.NextCursor, token, 400, "invalid_cursor")
	larger := f.fetch(t, barsQuery+"&timeframe=5m", token, 200, "")
	if larger.Count != 2 || larger.MaxHistory != 7 {
		t.Fatal(larger)
	}
	f.mu.Lock()
	f.historyEnd += int64(3 * time.Minute)
	f.mu.Unlock()
	f.fetch(t, barsQuery+"&timeframe=1m&cursor="+first.NextCursor, token, 410, "history_expired")
	for _, bad := range []string{"1m:3:2", "60s:3:5,1m:2:5", "5m:1001:2000", "2m:0:0", "1m:5"} {
		if _, err := parseOverrides(bad); err == nil {
			t.Fatal("accepted invalid config", bad)
		}
	}
}

// Independent reference: visit every trade in a bucket, including each
// 50ms boundary. The history optimization must reproduce the same OHLCV.
func referenceBar(t *testing.T, start, until int64) historyBar {
	t.Helper()
	g := newGenerator(instrument{"rim", "NQ"})
	bar := historyBar{StartNanos: start}
	for n := start; n < until; n += int64(md.BatchWidth) {
		b, err := g.next(n)
		if err != nil {
			t.Fatal(err)
		}
		for _, trade := range b.Trades {
			price := trade.PriceTicks
			if bar.Volume == 0 {
				bar.Open, bar.Low, bar.High = price, price, price
			}
			bar.Close = price
			bar.High = max(bar.High, price)
			bar.Low = min(bar.Low, price)
			bar.Volume += trade.Quantity
		}
	}
	return bar
}

func TestMinuteHistoryJoin(t *testing.T) {
	f := setup(t, token)
	// Join 17.65 seconds into a minute, then cross its boundary before fetching.
	const minute = int64(time.Minute)
	f.mu.Lock()
	f.historyEnd = 10*minute + int64(17650*time.Millisecond)
	f.mu.Unlock()
	c := f.connect(t)
	ack := request(t, c, `{"op":"subscribe","id":1,"broker":"tl","feed":"rim","symbol":"NQ","channel":"bars","timeframe":"1m"}`, "subscribed", "")
	if ack.HistoryPrefix == nil || *ack.HistoryPrefix != referenceBar(t, 10*minute, 10*minute+int64(17*time.Second)) {
		t.Fatal("incorrect minute prefix")
	}
	f.mu.Lock()
	f.historyEnd += minute
	f.mu.Unlock()
	p := f.fetch(t, barsQuery+"&timeframe=1m&limit=3&cursor="+ack.HistoryCursor, token, 200, "")
	if p.Count != 3 || p.MaxHistory != 20000 || p.MaxLimit != 1000 {
		t.Fatal(p)
	}
	for i, b := range p.Bars {
		start := int64(i+7) * minute
		if b != referenceBar(t, start, start+minute) {
			t.Fatalf("bad minute %d: %+v", i, b)
		}
	}
	request(t, c, `{"op":"subscribe","id":2,"broker":"rim","symbol":"NQ","channel":"bars","timeframe":"-1m"}`, "error", "invalid_timeframe")
}
