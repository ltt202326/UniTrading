// Package marketdata builds ordered trade batches and one-second candle snapshots.
// Each Stream belongs to one instrument and one trading session, with one writer.
package marketdata

import (
	"errors"
	"math"
	"time"
)

const BatchWidth = 50 * time.Millisecond

type Side uint8

const (
	Unknown Side = iota
	Buy
	Sell
)

// Seq is contiguous within this feed adapter's instrument/session, not an exchange-wide ID.
type Trade struct {
	Seq        uint64
	UnixNanos  int64
	PriceTicks int64
	Quantity   uint64
	Aggressor  Side
}

// Candle is cumulative for its second; replace earlier snapshots, never sum them.
type Candle struct {
	StartNanos             int64
	Open, High, Low, Close int64
	Volume                 uint64
}

type Batch struct {
	StartNanos int64
	Trades     []Trade
	Bar        Candle
}

var (
	ErrInvalid  = errors.New("invalid trade")
	ErrGap      = errors.New("sequence discontinuity: resync required")
	ErrLate     = errors.New("timestamp decreased or window already flushed")
	ErrOverflow = errors.New("volume overflow")
)

type Stream struct {
	lastSeq   uint64
	lastTime  int64
	watermark int64
	pending   Batch
}

func floor(t int64, width time.Duration) int64 { return t - t%int64(width) }

// Push accepts a first trade with any positive sequence. A later window returns
// the previous batch before starting the next one. Errors leave state unchanged.
func (s *Stream) Push(t Trade) (Batch, error) {
	if t.Seq == 0 || t.UnixNanos < 0 || t.Quantity == 0 || t.Aggressor > Sell {
		return Batch{}, ErrInvalid
	}
	if s.lastSeq != 0 && t.Seq != s.lastSeq+1 {
		return Batch{}, ErrGap
	}
	if t.UnixNanos < s.lastTime || t.UnixNanos < s.watermark {
		return Batch{}, ErrLate
	}
	bar := s.pending.Bar
	second := floor(t.UnixNanos, time.Second)
	if s.lastSeq == 0 || bar.StartNanos != second {
		bar = Candle{StartNanos: second, Open: t.PriceTicks, High: t.PriceTicks, Low: t.PriceTicks}
	}
	if t.Quantity > math.MaxUint64-bar.Volume {
		return Batch{}, ErrOverflow
	}
	bar.High = max(bar.High, t.PriceTicks)
	bar.Low = min(bar.Low, t.PriceTicks)
	bar.Close = t.PriceTicks
	bar.Volume += t.Quantity
	ready := s.FlushThrough(t.UnixNanos)
	s.pending.StartNanos = floor(t.UnixNanos, BatchWidth)
	s.pending.Bar = bar
	s.pending.Trades = append(s.pending.Trades, t)
	s.lastSeq, s.lastTime = t.Seq, t.UnixNanos
	return ready, nil
}

// FlushThrough advances an event-time watermark. Call on idle boundaries too,
// only when the source guarantees no earlier trades remain. Empty means no send.
func (s *Stream) FlushThrough(nanos int64) Batch {
	s.watermark = max(s.watermark, nanos)
	if len(s.pending.Trades) == 0 || floor(nanos, BatchWidth) <= s.pending.StartNanos {
		return Batch{}
	}
	b := s.pending
	s.pending.Trades = nil
	return b
}
