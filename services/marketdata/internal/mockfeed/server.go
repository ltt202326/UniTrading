// Package mockfeed serves synthetic trades only. It has no broker credentials
// or trading endpoints.
package mockfeed

import (
	"crypto/subtle"
	"errors"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"
	md "unitrading/marketdata"
)

const (
	maxClients = 256
	queueSize  = 128
	writeWait  = 3 * time.Second
	pongWait   = 45 * time.Second
)

type Server struct {
	rimToken, tdvToken string
	session            string
	slots              chan struct{}
	historySlots       chan struct{}
	limits             HistoryLimits
	periods            map[int64]barQuota
	historyEnd         int64 // exclusive, aligned to the next live event window, guarded by mu

	// Serialize control responses and batches so that ack boundaries are
	// unambiguous even when a client immediately reuses a stream ID.
	mu      sync.Mutex
	clients map[*peer]struct{}
	closed  bool
	writers sync.WaitGroup
}

type message struct {
	kind int
	data []byte
}

type peer struct {
	allowed   map[string]bool
	subs      map[uint16]subscription
	out       chan message
	done      chan struct{}
	closeCode int
}

// New accepts independent test grants. Assign the same random token to both
// feeds to exercise mixed subscriptions on a single connection.
func New(rimToken, tdvToken string) (*Server, error) {
	return NewWithLimits(rimToken, tdvToken, HistoryLimits{Bars: MaxBars, Ticks: MaxTicks})
}

func NewWithLimits(rimToken, tdvToken string, limits HistoryLimits) (*Server, error) {
	if limits.Bars < 1 || limits.Bars > MaxBars || limits.Ticks < 1 || limits.Ticks > MaxTicks {
		return nil, errors.New("invalid mock history limits")
	}
	for _, token := range []string{rimToken, tdvToken} {
		if token != "" && (len(token) < 32 || len(token) > 256 || strings.ContainsAny(token, " \r\n\t")) {
			return nil, errors.New("mock tokens must be 32–256 characters without whitespace")
		}
	}
	if rimToken == "" && tdvToken == "" {
		return nil, errors.New("configure MD_MOCK_RIM_TOKEN or MD_MOCK_TDV_TOKEN")
	}
	periods, err := parseOverrides(limits.Periods)
	if err != nil {
		return nil, err
	}
	now := time.Now()
	return &Server{
		rimToken: rimToken, tdvToken: tdvToken,
		session: "mock-" + strconv.FormatInt(now.UnixNano(), 10),
		limits:  limits, periods: periods, historySlots: make(chan struct{}, 8), historyEnd: now.Truncate(md.BatchWidth).UnixNano(),
		slots: make(chan struct{}, maxClients), clients: make(map[*peer]struct{}),
	}, nil
}

func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	history := r.URL.Path == "/v1/mock/history"
	if (!history && (r.URL.Path != "/v1/mock" || r.URL.RawQuery != "")) || r.Method != http.MethodGet || r.TLS == nil {
		http.NotFound(w, r)
		return
	}
	token, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
	allowed := map[string]bool{
		"rim": subtle.ConstantTimeCompare([]byte(token), []byte(s.rimToken)) == 1,
		"tdv": subtle.ConstantTimeCompare([]byte(token), []byte(s.tdvToken)) == 1,
	}
	if !ok || token == "" || len(r.Header.Values("Authorization")) != 1 || (!allowed["rim"] && !allowed["tdv"]) {
		w.Header().Set("WWW-Authenticate", "Bearer")
		http.Error(w, "unauthorized", http.StatusUnauthorized)
		return
	}
	if history {
		s.serveHistory(w, r, allowed)
		return
	}
	select {
	case s.slots <- struct{}{}:
		defer func() { <-s.slots }()
	default:
		http.Error(w, "busy", http.StatusServiceUnavailable)
		return
	}
	upgrader := websocket.Upgrader{HandshakeTimeout: writeWait}
	conn, err := upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	defer conn.Close()
	p := &peer{allowed: allowed, subs: make(map[uint16]subscription), out: make(chan message, queueSize), done: make(chan struct{})}
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return
	}
	s.clients[p] = struct{}{}
	s.writers.Add(1)
	s.mu.Unlock()
	go func() {
		defer s.writers.Done()
		defer conn.Close() // unblock ReadMessage on write timeout or queue overflow
		p.writeLoop(conn)
	}()
	defer func() {
		s.mu.Lock()
		s.remove(p, websocket.CloseNormalClosure)
		s.mu.Unlock()
	}()
	conn.SetReadLimit(1024)
	renew := func(string) error { return conn.SetReadDeadline(time.Now().Add(pongWait)) }
	conn.SetPongHandler(renew)
	if renew("") != nil {
		return
	}
	for {
		kind, data, err := conn.ReadMessage()
		if err != nil {
			return
		}
		s.mu.Lock()
		_, active := s.clients[p]
		if active {
			s.control(p, kind, data)
		}
		s.mu.Unlock()
		if !active {
			return
		}
	}
}

// Caller holds s.mu. Never block another subscriber or drop a delta and
// silently continue with a broken baseline.
func (s *Server) enqueue(p *peer, msg message) {
	select {
	case p.out <- msg:
	default:
		s.remove(p, websocket.CloseTryAgainLater)
	}
}

func (s *Server) remove(p *peer, code int) {
	if _, ok := s.clients[p]; ok {
		delete(s.clients, p)
		p.closeCode = code
		close(p.done)
	}
}

func (p *peer) writeLoop(conn *websocket.Conn) {
	ping := time.NewTicker(pongWait / 3)
	defer ping.Stop()
	for {
		select {
		case <-p.done:
			conn.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(p.closeCode, ""), time.Now().Add(writeWait))
			return
		default:
		}
		select {
		case <-p.done:
			continue
		case <-ping.C:
			if conn.WriteControl(websocket.PingMessage, nil, time.Now().Add(writeWait)) != nil {
				return
			}
		case msg := <-p.out:
			if conn.SetWriteDeadline(time.Now().Add(writeWait)) != nil || conn.WriteMessage(msg.kind, msg.data) != nil {
				return
			}
		}
	}
}

// Close also stops upgraded connections, which http.Server.Shutdown skips.
func (s *Server) Close() {
	s.mu.Lock()
	s.closed = true
	for p := range s.clients {
		s.remove(p, websocket.CloseGoingAway)
	}
	s.mu.Unlock()
	s.writers.Wait()
}
