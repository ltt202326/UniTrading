package mockfeed

import (
	"context"
	"time"

	md "unitrading/marketdata"
)

// Synthetic symbols only. All four use a price increment of 0.25.
var baseTicks = map[string]int64{"NQ": 80000, "MNQ": 80000, "ES": 22000, "MES": 22000}

type generator struct {
	stream md.Stream
	base   int64
}

func newGenerator(key instrument) *generator {
	base := baseTicks[key.symbol]
	// Distinct price bands make accidental cross-feed routing visible.
	if key.feed == "tdv" {
		base += 100
	}
	return &generator{base: base}
}

func newGenerators() map[instrument]*generator {
	sources := make(map[instrument]*generator)
	for symbol := range baseTicks {
		for _, feed := range []string{"rim", "tdv"} {
			key := instrument{feed, symbol}
			sources[key] = newGenerator(key)
		}
	}
	return sources
}

// The mock emits two trades per window at 5ms and 30ms. Address them
// by event time so prior days can be reproduced without a per-user cache.
const tradePeriod = int64(md.BatchWidth) / 2

func (g *generator) trade(index int64) md.Trade {
	seq := uint64(index) + 1
	side := md.Buy
	if index%2 == 1 {
		side = md.Sell
	}
	return md.Trade{
		Seq: seq, UnixNanos: index*tradePeriod + int64(5*time.Millisecond),
		PriceTicks: g.base + int64(seq%9) - 4, Quantity: 1 + seq%5, Aggressor: side,
	}
}

// Generate one complete window once per feed/symbol, shared by TL and
// native subscribers. Both channels consume exactly the same trades.
func (g *generator) next(start int64) (md.Batch, error) {
	for i := int64(0); i < 2; i++ {
		trade := g.trade(start/tradePeriod + i)
		if _, err := g.stream.Push(trade); err != nil {
			return md.Batch{}, err
		}
	}
	return g.stream.FlushThrough(start + int64(md.BatchWidth)), nil
}

// Run has a single owner. The synthetic event clock advances by one window
// per tick even if the OS delays a wake-up. It is not a live feed watermark.
func (s *Server) Run(ctx context.Context) error {
	sources := newGenerators()
	batches := make(map[instrument]md.Batch)
	s.mu.Lock()
	start := s.historyEnd
	s.mu.Unlock()
	// Seed the partial second so the first live candle includes trades
	// preceding startup, exactly as it will appear in closed history.
	for _, g := range sources {
		for t := start - start%int64(time.Second); t < start; t += int64(md.BatchWidth) {
			if _, err := g.next(t); err != nil {
				return err
			}
		}
	}
	ticker := time.NewTicker(md.BatchWidth)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return nil
		case <-ticker.C:
			for key, g := range sources {
				b, err := g.next(start)
				if err != nil {
					return err
				}
				batches[key] = b
			}
			s.publish(batches)
			start += int64(md.BatchWidth)
		}
	}
}
