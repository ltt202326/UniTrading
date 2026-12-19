package mockfeed

import (
	"errors"
	"strconv"
	"strings"
	"time"
)

// Timeframe.of() in broker-api allows custom lengths up to 366 days.
// Normalize by duration before looking up limits or accepting cursors.
const maxSeconds = 366 * 86400

func parseSeconds(raw string) int64 {
	if len(raw) < 2 || raw[0] < '1' || raw[0] > '9' {
		return 0
	}
	n, err := strconv.ParseUint(raw[:len(raw)-1], 10, 32)
	if err != nil {
		return 0
	}
	unit := map[byte]int64{'s': 1, 'm': 60, 'h': 3600, 'd': 86400}[raw[len(raw)-1]]
	seconds := int64(n) * unit
	if seconds > maxSeconds {
		return 0
	}
	return seconds
}

func (c *command) normalizePeriod() bool {
	if c.Channel == "ticks" {
		return c.Timeframe == ""
	}
	if c.Timeframe == "" {
		c.Timeframe = "1s"
	}
	seconds := parseSeconds(c.Timeframe)
	if seconds == 0 {
		return false
	}
	c.width = seconds * int64(time.Second)
	return true
}

type barQuota struct {
	page  int
	depth int
}

// Each interval has an independent rolling lookback measured in closed
// bars. Aliases (e.g. 60s and 1m) always resolve to the same policy.
func (s *Server) quota(seconds int64) barQuota {
	q, ok := s.periods[seconds]
	if !ok {
		switch {
		case seconds == 1:
			q = barQuota{1000, 10000}
		case seconds < 60:
			q = barQuota{1000, 15000}
		case seconds == 60:
			q = barQuota{1000, 20000}
		case seconds < 1800:
			q = barQuota{800, 12000}
		case seconds < 3600:
			q = barQuota{600, 8000}
		case seconds < 86400:
			q = barQuota{500, 5000}
		default:
			q = barQuota{300, 2000}
		}
	}
	q.page = min(s.limits.Bars, q.page)
	return q
}

// Format: 1m:500:10000,5m:300:6000. Reject duplicate durations and
// invalid overrides at startup, before opening the listener.
func parseOverrides(raw string) (map[int64]barQuota, error) {
	out := make(map[int64]barQuota)
	if raw == "" {
		return out, nil
	}
	for _, item := range strings.Split(raw, ",") {
		parts := strings.Split(item, ":")
		if len(parts) != 3 {
			return nil, errors.New("expected timeframe:page:depth")
		}
		seconds := parseSeconds(parts[0])
		page, e1 := strconv.Atoi(parts[1])
		depth, e2 := strconv.Atoi(parts[2])
		_, duplicate := out[seconds]
		if seconds == 0 || duplicate || e1 != nil || e2 != nil || page < 1 || page > MaxBars || depth < page {
			return nil, errors.New("invalid or duplicate history timeframe quota")
		}
		out[seconds] = barQuota{page, depth}
	}
	return out, nil
}
