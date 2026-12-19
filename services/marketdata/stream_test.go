package marketdata

import (
	"math"
	"slices"
	"testing"
	"time"
)

func TestBothViews(t *testing.T) {
	var s Stream
	trades := []Trade{{7, 0, 100, 1, Buy}, {8, 1, 110, 2, Sell}, {9, 1, 90, 3, Unknown}, {10, 49_999_999, 101, 4, Buy}}
	for _, tr := range trades {
		if b, err := s.Push(tr); err != nil || len(b.Trades) > 0 {
			t.Fatal(b, err)
		}
	}
	b, err := s.Push(Trade{11, 50_000_000, 99, 1, Unknown})
	if err != nil || !slices.Equal(b.Trades, trades) || b.Bar != (Candle{0, 100, 110, 90, 101, 10}) {
		t.Fatal(b, err)
	}
	if got := s.FlushThrough(99_999_999); len(got.Trades) > 0 {
		t.Fatal(got)
	}
	next := s.FlushThrough(100_000_000)
	if next.StartNanos != 50_000_000 || len(next.Trades) != 1 || next.Bar != (Candle{0, 100, 110, 90, 99, 11}) {
		t.Fatal(next)
	}
	if got := s.FlushThrough(100_000_000); len(got.Trades) > 0 {
		t.Fatal(got)
	}
	_, err = s.Push(Trade{12, 999_999_999, 102, 5, Sell})
	if err != nil {
		t.Fatal(err)
	}
	prev, err := s.Push(Trade{13, 1_000_000_000, -2, 7, Buy})
	if err != nil || prev.Bar.Volume != 16 || prev.Bar.Close != 102 {
		t.Fatal(prev, err)
	}
	if got := s.FlushThrough(2_000_000_000); got.Bar != (Candle{1_000_000_000, -2, -2, -2, -2, 7}) {
		t.Fatal(got)
	}
}

func TestRejectWithoutMutation(t *testing.T) {
	var s Stream
	first := Trade{1, 10, 100, math.MaxUint64, Buy}
	if _, err := s.Push(first); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		trade Trade
		err   error
	}{
		{first, ErrGap}, {Trade{3, 11, 1, 1, Buy}, ErrGap}, {Trade{2, 9, 1, 1, Buy}, ErrLate},
		{Trade{2, 11, 1, 0, Buy}, ErrInvalid}, {Trade{2, 11, 1, 1, 9}, ErrInvalid},
		{Trade{2, 60_000_000, 1, 1, Buy}, ErrOverflow},
	} {
		if b, err := s.Push(tc.trade); err != tc.err || len(b.Trades) > 0 {
			t.Fatal(tc, b, err)
		}
	}
	b := s.FlushThrough(int64(BatchWidth))
	if !slices.Equal(b.Trades, []Trade{first}) || b.Bar.High != 100 || b.Bar.Volume != math.MaxUint64 {
		t.Fatal(b)
	}
	if _, err := s.Push(Trade{2, 49_000_000, 100, 1, Buy}); err != ErrLate {
		t.Fatal(err)
	}
	if _, err := s.Push(Trade{2, int64(time.Second), 100, 1, Buy}); err != nil {
		t.Fatal(err)
	}
}

func TestSeparateStreams(t *testing.T) {
	var nq, es Stream
	for i, s := range []*Stream{&nq, &es} {
		if _, err := s.Push(Trade{1, 1, int64(i), 1, Buy}); err != nil {
			t.Fatal(err)
		}
	}
	if nq.FlushThrough(50000000).Bar.Close != 0 || es.FlushThrough(50000000).Bar.Close != 1 {
		t.Fatal("crossed instruments")
	}
}
