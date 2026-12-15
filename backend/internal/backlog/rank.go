package backlog

// Rank is a sortable string that orders items inside one priority (spec
// §2.12: "the file's row order decides after priority"). Ranks use the
// digits 0-9a-z and compare as plain strings, so an item can always be put
// between two others without touching them.

const rankDigits = "0123456789abcdefghijklmnopqrstuvwxyz"

func rankIdx(c byte) int {
	switch {
	case c >= '0' && c <= '9':
		return int(c - '0')
	case c >= 'a' && c <= 'z':
		return int(c-'a') + 10
	}
	return 0
}

// RankBetween returns a rank r with a < r < b. An empty a means "before
// everything", an empty b means "after everything". It requires a < b when
// both are set; otherwise it returns a rank after a.
func RankBetween(a, b string) string {
	if a != "" && b != "" && a >= b {
		b = ""
	}
	var out []byte
	upper := b != ""
	for i := 0; ; i++ {
		da := 0
		if i < len(a) {
			da = rankIdx(a[i])
		}
		db := len(rankDigits)
		if upper && i < len(b) {
			db = rankIdx(b[i])
		}
		if db-da > 1 {
			out = append(out, rankDigits[(da+db)/2])
			return string(out)
		}
		out = append(out, rankDigits[da])
		if db != da {
			upper = false // out is now below b whatever follows
		}
	}
}

// InitialRanks spreads n ranks evenly at a fixed width, for imports that
// keep file order (3 characters for up to ~46,000 items).
func InitialRanks(n int) []string {
	out := make([]string, n)
	if n == 0 {
		return out
	}
	width, span := 1, 36
	for span < (n+1)*8 { // gaps of at least 4 for later moves, in the lower half
		width++
		span *= 36
	}
	for i := range out {
		out[i] = rankFormat(int64(i+1)*int64(span)/int64(2*(n+1)), width) // lower half: the upper half is room for appends
	}
	return out
}

func rankFormat(v int64, width int) string {
	b := make([]byte, width)
	for i := width - 1; i >= 0; i-- {
		b[i] = rankDigits[v%36]
		v /= 36
	}
	return string(b)
}

// RankAfter returns a rank after last that stays short when items are
// appended one after another: last plus one at the same width, or last
// with one more digit when the width is used up.
func RankAfter(last string) string {
	if last == "" {
		return "i"
	}
	b := []byte(last)
	for i := len(b) - 1; i >= 0; i-- {
		if d := rankIdx(b[i]); d < 35 {
			b[i] = rankDigits[d+1]
			return string(b)
		}
		b[i] = '0' // carry, keeping the width
	}
	return last + "i"
}
