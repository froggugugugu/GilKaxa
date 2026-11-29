package auth

import (
	"sync"
	"time"

	"gilkaxa/server/internal/store"
)

// 既定のレート制限(アカウント単位)。実利用の同期は数秒に 1 回程度なので十分に緩い。
const (
	DefaultRateLimit  = 600
	DefaultRateWindow = time.Minute
	// DefaultPreAuthRateLimit は署名の検証前の IP 単位の上限(1 分あたり)。アカウント単位より緩くし、正常な同期を止めない。
	DefaultPreAuthRateLimit = 1200
)

// RateLimiter はキーごとの固定窓カウンタ(メモリ内。再起動で消える)。時計は注入。
type RateLimiter struct {
	limit  int
	window time.Duration
	clock  store.Clock

	mu      sync.Mutex
	buckets map[string]*bucket
	lastGC  time.Time
}

type bucket struct {
	start time.Time
	n     int
}

// NewRateLimiter は window あたり limit 回まで許可する。limit<=0 / window<=0 は既定値。clock が nil なら実時計。
func NewRateLimiter(limit int, window time.Duration, clock store.Clock) *RateLimiter {
	if limit <= 0 {
		limit = DefaultRateLimit
	}
	if window <= 0 {
		window = DefaultRateWindow
	}
	if clock == nil {
		clock = store.SystemClock
	}
	return &RateLimiter{limit: limit, window: window, clock: clock, buckets: map[string]*bucket{}}
}

// Allow は 1 回分を数える。超過なら ok=false と再試行までの待ち時間(1 秒単位に切り上げ済み、最小 1 秒)。
func (l *RateLimiter) Allow(key string) (ok bool, retryAfter time.Duration) {
	now := l.clock.Now()
	l.mu.Lock()
	defer l.mu.Unlock()
	if now.Sub(l.lastGC) >= l.window {
		for k, b := range l.buckets {
			if now.Sub(b.start) >= l.window {
				delete(l.buckets, k)
			}
		}
		l.lastGC = now
	}
	b := l.buckets[key]
	if b == nil || now.Sub(b.start) >= l.window {
		b = &bucket{start: now}
		l.buckets[key] = b
	}
	if b.n >= l.limit {
		wait := b.start.Add(l.window).Sub(now)
		if wait < time.Second {
			wait = time.Second
		}
		return false, wait.Truncate(time.Second) + ceilSecond(wait)
	}
	b.n++
	return true, 0
}

// ceilSecond は wait の端数があれば 1 秒を返す(Truncate と足して切り上げにする)。
func ceilSecond(wait time.Duration) time.Duration {
	if wait%time.Second != 0 {
		return time.Second
	}
	return 0
}
