// Command mockfeed runs the TLS-only synthetic market data endpoint.
package main

import (
	"context"
	"crypto/tls"
	"flag"
	"log"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"unitrading/marketdata/internal/mockfeed"
)

func main() {
	addr := flag.String("listen", "127.0.0.1:8443", "WSS listen address")
	cert := flag.String("cert", "", "server certificate PEM")
	key := flag.String("key", "", "server private key PEM")
	bars := flag.Int("history-bars", mockfeed.MaxBars, "global cap on completed bars per request")
	ticks := flag.Int("history-ticks", mockfeed.MaxTicks, "maximum trades per request")
	periods := flag.String("history-periods", "", "per-period caps, e.g. 1m:500:10000,5m:300:6000 (timeframe:page:depth)")
	flag.Parse()
	if *cert == "" || *key == "" {
		log.Fatal("both -cert and -key are required")
	}
	feed, err := mockfeed.NewWithLimits(os.Getenv("MD_MOCK_RIM_TOKEN"), os.Getenv("MD_MOCK_TDV_TOKEN"), mockfeed.HistoryLimits{Bars: *bars, Ticks: *ticks, Periods: *periods})
	if err != nil {
		log.Fatal(err)
	}
	server := &http.Server{
		Addr: *addr, Handler: feed, ReadHeaderTimeout: 5 * time.Second, IdleTimeout: 30 * time.Second,
		MaxHeaderBytes: 8192, TLSConfig: &tls.Config{MinVersion: tls.VersionTLS12},
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	result := make(chan error, 2)
	go func() { result <- feed.Run(ctx) }()
	go func() { result <- server.ListenAndServeTLS(*cert, *key) }()
	err = <-result
	stop()
	server.Close()
	feed.Close()
	if err != nil && err != http.ErrServerClosed {
		log.Fatal(err)
	}
}
