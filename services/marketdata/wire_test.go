package marketdata

import (
	"bytes"
	"encoding/hex"
	"math"
	"testing"
)

func TestRecordWidths(t *testing.T) {
	for _, tc := range []struct {
		price int64
		ns    int64
		qty   uint64
		width int
	}{
		{-32, 0, 63, 4}, {31, 49_999_000, 1, 4}, {32, 0, 1, 8}, {-33, 0, 1, 8}, {0, 1, 1, 8},
		{0, 0, 64, 8}, {32767, 0, 65535, 8}, {-32768, 0, 1, 8}, {32768, 0, 1, 20},
		{0, 0, 65536, 20}, {math.MinInt64, 0, math.MaxUint64, 20},
	} {
		b := Batch{Trades: []Trade{{1, 0, 0, 1, Buy}, {2, tc.ns, tc.price, tc.qty, Sell}}}
		p, err := EncodeTrades(42, b)
		if err != nil || len(p) != 30+4+tc.width {
			t.Fatal(tc, len(p), err)
		}
	}
}
func TestGoldenAndInvalid(t *testing.T) {
	b := Batch{Trades: []Trade{{1, 0, 100, 1, Buy}, {2, 1000, 131, 63, Sell}, {3, 1000, 99, 1, Unknown}, {4, 49_999_999, 100, 64, Buy}}, Bar: Candle{0, 100, 131, 99, 100, 129}}
	p, err := EncodeTrades(42, b)
	if err != nil || hex.EncodeToString(p) != "0100002a000000000000000000000000000000010004000000000000006410000001200017ff0000180152faf07f00010040" {
		t.Fatal(p, err)
	}
	for _, bad := range []Batch{{}, {Trades: make([]Trade, 65536)}, {Trades: []Trade{{1, 50_000_000, 1, 1, Buy}}}, {Trades: []Trade{{math.MaxUint64, 0, 0, 1, Buy}, {0, 1, 0, 1, Sell}}}} {
		if p, err := EncodeTrades(42, bad); err == nil || p != nil {
			t.Fatal("accepted invalid input")
		}
	}
	e := NewCandleEncoder(42)
	first, err := e.Encode(b, false)
	if err != nil || first[1] != kindSnapshot {
		t.Fatal(err)
	}
	if _, err = e.Encode(b, false); err != ErrGap {
		t.Fatal(err)
	}
	next := Batch{50_000_000, []Trade{{5, 50_000_000, 101, 3, Sell}}, Candle{0, 100, 131, 99, 101, 132}}
	bad := next
	bad.Bar.High = 90
	if _, err = e.Encode(bad, false); err != ErrInvalid {
		t.Fatal(err)
	}
	p, err = e.Encode(next, false)
	if err != nil || p[1] != kindClose || !bytes.Equal(p[22:], []byte{1, 0, 3}) {
		t.Fatal(p, err)
	}
	swing := Batch{100_000_000, []Trade{{6, 100_000_000, 140, 10, Buy}, {7, 100_000_001, 80, 20, Sell}, {8, 100_000_002, 100, 1, Unknown}}, Candle{0, 100, 140, 80, 100, 163}}
	p, err = e.Encode(swing, false)
	if err != nil || p[1] != kindExtremes || !bytes.Equal(p[22:], []byte{255, 0, 31, 9, 19}) {
		t.Fatal(p, err)
	}
	next = Batch{150_000_000, []Trade{{9, 150_000_000, 101, 1, Buy}}, Candle{0, 100, 140, 80, 101, 164}}
	if p, err = e.Encode(next, true); err != nil || p[1] != kindSnapshot {
		t.Fatal(p, err)
	}
}
