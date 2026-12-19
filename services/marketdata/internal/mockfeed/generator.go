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
	seq    uint64
}

func newGenerators() map[instrument]*generator {
	sources := make(map[instrument]*generator)
	for symbol, price := range baseTicks {
		sources[instrument{"rim", symbol}] = &generator{base: price}
		// Distinct price bands make accidental cross-feed routing visible.
		sources[instrument{"tdv", symbol}] = &generator{base: price + 100}
	}
	return sources
}

// Generate one complete window once per feed/symbol, shared by TL and
// native subscribers. Both channels consume exactly the same trades.
func (g *generator) next(start int64) (md.Batch, error) {
	for i, offset := range []time.Duration{5 * time.Millisecond, 30 * time.Millisecond} {
		g.seq++
		trade := md.Trade{
			Seq: g.seq, UnixNanos: start + int64(offset),
			PriceTicks: g.base + int64(g.seq%9) - 4, Quantity: 1 + g.seq%5, Aggressor: []md.Side{md.Buy, md.Sell}[i],
		}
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
	start := time.Now().Truncate(md.BatchWidth).UnixNano()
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
