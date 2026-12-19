// Command vectors emits reproducible Go frames and their uncompressed values.
// It does not connect to any market data provider.
package main

import (
	"fmt"
	"math"
	"math/rand"
	"os"
	"unitrading/marketdata"
)

func check(err error) {
	if err != nil {
		panic(err)
	}
}
func main() {
	e := marketdata.NewCandleEncoder(42)
	trades, bytes := 0, 0
	emit := func(b marketdata.Batch) {
		if len(b.Trades) == 0 {
			return
		}
		p, err := marketdata.EncodeTrades(42, b)
		check(err)
		q, err := e.Encode(b, false)
		check(err)
		fmt.Printf("%x %x %d", p, q, b.StartNanos)
		c := b.Bar
		fmt.Printf(" %d,%d,%d,%d,%d,%d", c.StartNanos, c.Open, c.High, c.Low, c.Close, c.Volume)
		for _, t := range b.Trades {
			fmt.Printf(" %d,%d,%d,%d,%d", t.Seq, t.UnixNanos, t.PriceTicks, t.Quantity, t.Aggressor)
		}
		fmt.Println()
		trades += len(b.Trades)
		bytes += len(p) - 30
	}
	var s marketdata.Stream
	var seq uint64
	push := func(ns, price int64, qty uint64, side marketdata.Side) {
		seq++
		b, err := s.Push(marketdata.Trade{Seq: seq, UnixNanos: ns, PriceTicks: price, Quantity: qty, Aggressor: side})
		check(err)
		emit(b)
	}
	push(0, 100, 1, 1)
	push(1000, 131, 63, 2)
	push(1000, 99, 1, 0)
	push(49_999_999, 100, 64, 1)
	push(50_000_000, 101, 3, 2)
	push(100_000_000, 140, 10, 1)
	push(100_000_001, 80, 20, 2)
	push(100_000_002, 100, 1, 0)
	push(150_000_000, math.MaxInt64, 65536, 0)
	push(150_000_001, math.MinInt64, 1, 2)
	push(1_000_000_000, -1, math.MaxUint64, 1)
	rng := rand.New(rand.NewSource(42))
	price := int64(110400)
	for i := int64(40); i < 2040; i++ {
		n := rng.Intn(16)
		for j := 0; j < n; j++ {
			price += int64(rng.Intn(11) - 5)
			stamp := i*50_000_000 + int64(j)*1_000_000
			if i%2 == 1 {
				stamp += int64(rng.Intn(1000))
			}
			push(stamp, price, uint64(rng.Intn(80)+1), marketdata.Side(rng.Intn(3)))
		}
	}
	emit(s.FlushThrough(math.MaxInt64))
	fmt.Fprintf(os.Stderr, "%d trades, %d record bytes (excluding headers)\n", trades, bytes)
}
