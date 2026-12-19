package mockfeed

import (
	"bytes"
	"context"
	"encoding/binary"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
	md "unitrading/marketdata"
)

var token = strings.Repeat("a", 32)

type fixture struct {
	*Server
	url    string
	dialer websocket.Dialer
}

func setup(t *testing.T, tdv string) *fixture {
	t.Helper()
	return setupWithLimits(t, tdv, HistoryLimits{Bars: MaxBars, Ticks: MaxTicks})
}

func setupWithLimits(t *testing.T, tdv string, limits HistoryLimits) *fixture {
	t.Helper()
	s, err := NewWithLimits(token, tdv, limits)
	if err != nil {
		t.Fatal(err)
	}
	ts := httptest.NewTLSServer(s)
	t.Cleanup(ts.Close)
	t.Cleanup(s.Close)
	return &fixture{s, "wss" + strings.TrimPrefix(ts.URL, "https") + "/v1/mock",
		websocket.Dialer{TLSClientConfig: ts.Client().Transport.(*http.Transport).TLSClientConfig, HandshakeTimeout: 3 * time.Second}}
}

func (f *fixture) connect(t *testing.T) *websocket.Conn {
	t.Helper()
	c, _, err := f.dialer.Dial(f.url, http.Header{"Authorization": {"Bearer " + token}})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close() })
	c.SetReadDeadline(time.Now().Add(5 * time.Second))
	return c
}

func request(t *testing.T, c *websocket.Conn, data string, wantOp, wantErr string) reply {
	t.Helper()
	if err := c.WriteMessage(websocket.TextMessage, []byte(data)); err != nil {
		t.Fatal(err)
	}
	var r reply
	if err := c.ReadJSON(&r); err != nil {
		t.Fatal(err)
	}
	if !r.Mock || r.Op != wantOp || r.Error != wantErr {
		t.Fatalf("unexpected reply %+v", r)
	}
	return r
}

func frames(t *testing.T, c *websocket.Conn, n int) map[uint16][]byte {
	t.Helper()
	got := map[uint16][]byte{}
	for i := 0; i < n; i++ {
		kind, data, err := c.ReadMessage()
		if err != nil || kind != websocket.BinaryMessage || len(data) < 22 || data[0] != 1 {
			t.Fatalf("unexpected frame %x, %v", data, err)
		}
		id := binary.BigEndian.Uint16(data[2:])
		if got[id] != nil {
			t.Fatal("duplicate frame", id)
		}
		got[id] = data
	}
	return got
}

func TestHandshakeAndPermissions(t *testing.T) {
	if _, err := New("", ""); err == nil {
		t.Fatal("missing configuration accepted")
	}
	if _, err := New("short", ""); err == nil {
		t.Fatal("short token accepted")
	}
	f := setup(t, strings.Repeat("b", 32))
	for _, tc := range []struct {
		suffix, auth string
		status       int
	}{
		{"", "", 401}, {"", "Bearer wrong", 401}, {"?token=ignored", "Bearer " + token, 404},
	} {
		c, resp, err := f.dialer.Dial(f.url+tc.suffix, http.Header{"Authorization": {tc.auth}})
		if err == nil {
			c.Close()
			t.Fatal("unexpected upgrade")
		}
		if resp == nil || resp.StatusCode != tc.status {
			t.Fatal(err, resp)
		}
		resp.Body.Close()
	}
	c := f.connect(t)
	for data, code := range map[string]string{
		`{"op":"subscribe","id":1,"broker":"tl","feed":"tdv","symbol":"NQ","channel":"ticks"}`: "forbidden_feed",
		`{"op":"subscribe","id":1,"broker":"tdv","symbol":"NQ","channel":"ticks"}`:             "forbidden_feed",
		`{"op":"subscribe","id":1,"broker":"tl"}`:                                              "invalid_feed",
		`{"op":"subscribe","id":1,"broker":"rim","feed":"tdv"}`:                                "invalid_feed",
		`{"op":"subscribe","id":1,"broker":"rim","symbol":"X"}`:                                "invalid_symbol",
		`{"op":"subscribe","id":1,"broker":"rim","symbol":"ES","channel":"order"}`:             "invalid_channel",
		`{"op":"unsubscribe","id":3}`:                                                          "unknown_id",
		`{"op":"order","id":1}`:                                                                "invalid_command",
		`{"op":"subscribe","id":1,"unexpected":true}`:                                          "invalid_command",
		`{}{}`: "invalid_command",
	} {
		request(t, c, data, "error", code)
	}
	const valid = `{"op":"subscribe","id":1,"broker":"tl","feed":"rim","symbol":"NQ","channel":"bars"}`
	request(t, c, valid, "subscribed", "")
	request(t, c, valid, "error", "id_in_use")
}

func TestRoutingAndSwitch(t *testing.T) {
	f := setup(t, token)
	c := f.connect(t)
	other := f.connect(t)
	r := request(t, c, `{"op":"subscribe","id":1,"broker":"rim","symbol":"NQ","channel":"ticks"}`, "subscribed", "")
	if r.Feed != "rim" || r.TickSize != "0.25" || r.Session == "" || r.ID != 1 {
		t.Fatal(r)
	}
	request(t, c, `{"op":"subscribe","id":2,"broker":"tdv","symbol":"NQ","channel":"ticks"}`, "subscribed", "")
	request(t, c, `{"op":"subscribe","id":3,"broker":"tl","feed":"tdv","symbol":"NQ","channel":"ticks"}`, "subscribed", "")
	request(t, c, `{"op":"subscribe","id":4,"broker":"tl","feed":"rim","symbol":"NQ","channel":"bars"}`, "subscribed", "")
	request(t, other, `{"op":"subscribe","id":1,"broker":"tl","feed":"rim","symbol":"NQ","channel":"ticks"}`, "subscribed", "")
	sources := newGenerators()
	step := func(i int64) {
		batches := map[instrument]md.Batch{}
		for key, g := range sources {
			b, err := g.next(i * int64(md.BatchWidth))
			if err != nil {
				t.Fatal(err)
			}
			batches[key] = b
		}
		f.publish(batches)
	}
	for i := int64(0); i < 2; i++ {
		step(i)
		got := frames(t, c, 4)
		peerTick := frames(t, other, 1)[1]
		if !bytes.Equal(got[1], peerTick) || !bytes.Equal(got[2][4:], got[3][4:]) || bytes.Equal(got[1][4:], got[2][4:]) {
			t.Fatal("incorrect TL routing or connection isolation")
		}
		if !bytes.Equal(got[1][4:22], got[4][4:22]) || binary.BigEndian.Uint64(got[1][12:]) != uint64(1+i*2) {
			t.Fatal("sequence mismatch")
		}
		if i == 0 && (got[4][1] != 1 || !bytes.Equal(got[4][22:30], got[1][22:30])) || i == 1 && got[4][1] < 2 {
			t.Fatal("wrong candle baseline")
		}
	}
	request(t, c, `{"op":"unsubscribe","id":4}`, "unsubscribed", "")
	step(2)
	if frames(t, c, 3)[4] != nil {
		t.Fatal("data after unsubscribe")
	}
	request(t, c, `{"op":"subscribe","id":4,"broker":"tl","feed":"tdv","symbol":"NQ","channel":"bars"}`, "subscribed", "")
	step(3)
	switched := frames(t, c, 4)[4]
	if switched[1] != 1 || binary.BigEndian.Uint64(switched[22:]) != 80097 || binary.BigEndian.Uint64(switched[54:]) != 24 {
		t.Fatalf("expected new cumulative TDV snapshot %x", switched)
	}
}

func TestSlowConsumerIsolation(t *testing.T) {
	s, _ := New(token, "")
	key := instrument{"rim", "ES"}
	makePeer := func() *peer {
		p := &peer{subs: map[uint16]subscription{1: {key, md.NewCandleEncoder(1)}}, out: make(chan message, 1), done: make(chan struct{})}
		s.clients[p] = struct{}{}
		return p
	}
	slow, fast := makePeer(), makePeer()
	g := newGenerators()[key]
	for i := int64(0); i < 3; i++ {
		b, err := g.next(i * int64(md.BatchWidth))
		if err != nil {
			t.Fatal(err)
		}
		s.publish(map[instrument]md.Batch{key: b})
		select {
		case msg := <-fast.out:
			if binary.BigEndian.Uint64(msg.data[12:]) != uint64(1+2*i) {
				t.Fatal("gap on healthy peer")
			}
		default:
			t.Fatal("healthy peer stalled")
		}
	}
	if slow.closeCode != 1013 || len(s.clients) != 1 {
		t.Fatal("slow peer was not evicted")
	}
	s.Close()
}

func TestTimedFeedAndShutdown(t *testing.T) {
	f := setup(t, "")
	c := f.connect(t)
	request(t, c, `{"op":"subscribe","id":1,"broker":"tl","feed":"rim","symbol":"MES","channel":"ticks"}`, "subscribed", "")
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- f.Run(ctx) }()
	first, second := frames(t, c, 1)[1], frames(t, c, 1)[1]
	if binary.BigEndian.Uint64(second[4:])-binary.BigEndian.Uint64(first[4:]) != 50000000 {
		t.Fatal("window width changed")
	}
	cancel()
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	f.Close()
	for {
		_, _, err := c.ReadMessage()
		if websocket.IsCloseError(err, websocket.CloseGoingAway) {
			break
		}
		if err != nil {
			t.Fatal(err)
		}
	}
}

func TestLimitsAndEmptyBatches(t *testing.T) {
	s, _ := New(token, "")
	p := &peer{allowed: map[string]bool{"rim": true}, subs: make(map[uint16]subscription), out: make(chan message, queueSize), done: make(chan struct{})}
	s.clients[p] = struct{}{}
	defer s.Close()
	for id := uint16(1); id <= maxSubscriptions+1; id++ {
		result := s.apply(p, command{Op: "subscribe", ID: id, Broker: "rim", Symbol: "ES", Channel: "ticks"})
		if id <= maxSubscriptions && result.Error != "" || id > maxSubscriptions && result.Error != "subscription_limit" {
			t.Fatal(id, result)
		}
	}
	s.publish(map[instrument]md.Batch{{"rim", "ES"}: {}})
	if len(p.out) != 0 || len(p.subs) != maxSubscriptions {
		t.Fatal("empty batch or subscription cap mishandled")
	}
}
