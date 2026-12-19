package marketdata

import (
	"encoding/binary"
	"math"
	"time"
)

const (
	kindTrades byte = iota
	kindSnapshot
	kindClose
	kindExtremes
)
const headerSize = 22

var be = binary.BigEndian

// validate the complete batch before advancing an encoder or returning bytes.
func header(stream uint16, b Batch) ([]byte, error) {
	n := len(b.Trades)
	if n == 0 || n > math.MaxUint16 || b.StartNanos < 0 || floor(b.StartNanos, BatchWidth) != b.StartNanos {
		return nil, ErrInvalid
	}
	first := b.Trades[0].Seq
	if first == 0 || first > math.MaxUint64-uint64(n-1) {
		return nil, ErrGap
	}
	last := b.StartNanos
	for i, t := range b.Trades {
		if t.Seq != first+uint64(i) {
			return nil, ErrGap
		}
		if t.UnixNanos < last || t.UnixNanos-b.StartNanos >= int64(BatchWidth) {
			return nil, ErrLate
		}
		if t.Aggressor > Sell || t.Quantity == 0 {
			return nil, ErrInvalid
		}
		last = t.UnixNanos
	}
	p := make([]byte, headerSize, headerSize+8+n*4)
	p[0] = 1
	be.PutUint16(p[2:], stream)
	be.PutUint64(p[4:], uint64(b.StartNanos))
	be.PutUint64(p[12:], first)
	be.PutUint16(p[20:], uint16(n))
	return p, nil
}

// EncodeTrades is self-contained: the anchor is the first trade's absolute price.
// In particular, a signed subtraction crossing the int64 boundary must not wrap.
func EncodeTrades(stream uint16, b Batch) ([]byte, error) {
	p, err := header(stream, b)
	if err != nil {
		return nil, err
	}
	p[1] = kindTrades
	prev := b.Trades[0].PriceTicks
	p = be.AppendUint64(p, uint64(prev))
	for _, t := range b.Trades {
		ns := uint32(t.UnixNanos - b.StartNanos)
		d := t.PriceTicks - prev
		fits := (d < 0) == (t.PriceTicks < prev)
		side := uint32(t.Aggressor) << 28
		switch {
		case fits && ns%1000 == 0 && d >= -32 && d <= 31 && t.Quantity <= 63:
			p = be.AppendUint32(p, side|((ns/1000)<<12)|((uint32(d)&63)<<6)|uint32(t.Quantity))
		case fits && d >= math.MinInt16 && d <= math.MaxInt16 && t.Quantity <= math.MaxUint16:
			p = be.AppendUint32(p, 1<<30|side|ns)
			p = be.AppendUint16(p, uint16(d))
			p = be.AppendUint16(p, uint16(t.Quantity))
		default:
			p = be.AppendUint32(p, 2<<30|side|ns)
			p = be.AppendUint64(p, uint64(t.PriceTicks))
			p = be.AppendUint64(p, t.Quantity)
		}
		prev = t.PriceTicks
	}
	return p, nil
}

// CandleEncoder is single-writer and bound to one subscription for its lifetime.
// Start a new encoder and decoder on resync. Do not skip emitted deltas.
type CandleEncoder struct {
	stream     uint16
	lastSeq    uint64
	lastWindow int64
	previous   Candle
}

func NewCandleEncoder(stream uint16) *CandleEncoder { return &CandleEncoder{stream: stream} }

func (e *CandleEncoder) Encode(b Batch, forceSnapshot bool) ([]byte, error) {
	p, err := header(e.stream, b)
	if err != nil {
		return nil, err
	}
	if e.lastSeq != 0 {
		if b.Trades[0].Seq != e.lastSeq+1 {
			return nil, ErrGap
		}
		if b.StartNanos <= e.lastWindow {
			return nil, ErrLate
		}
	}
	c, old := b.Bar, e.previous
	if c.StartNanos != floor(b.StartNanos, time.Second) || c.Volume == 0 ||
		c.Low > min(c.Open, c.Close) || c.High < max(c.Open, c.Close) {
		return nil, ErrInvalid
	}
	p = appendCandle(p, old, c, forceSnapshot)
	e.previous = c
	e.lastWindow = b.StartNanos
	e.lastSeq = b.Trades[len(b.Trades)-1].Seq
	return p, nil
}

func appendCandle(p []byte, old, c Candle, force bool) []byte {
	// Unsigned distances handle the full signed price range.
	up := uint64(c.High) - uint64(old.High)
	down := uint64(old.Low) - uint64(c.Low)
	delta := c.Close - old.Close
	vol := c.Volume - old.Volume
	if !force && old.Volume != 0 && old.StartNanos == c.StartNanos && old.Open == c.Open &&
		c.Volume > old.Volume && vol <= 65535 && c.High >= old.High && c.Low <= old.Low &&
		up <= 255 && down <= 255 && (delta < 0) == (c.Close < old.Close) && delta >= -128 && delta <= 127 {
		p[1] = kindClose
		p = append(p, byte(delta))
		p = be.AppendUint16(p, uint16(vol))
		if c.High != max(old.High, c.Close) || c.Low != min(old.Low, c.Close) {
			p[1] = kindExtremes
			p = append(p, byte(up), byte(down))
		}
		return p
	}
	p[1] = kindSnapshot
	for _, v := range []int64{c.Open, c.High, c.Low, c.Close} {
		p = be.AppendUint64(p, uint64(v))
	}
	return be.AppendUint64(p, c.Volume)
}
