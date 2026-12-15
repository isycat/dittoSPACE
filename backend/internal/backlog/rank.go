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

// InitialRanks spreads n ranks evenly, for imports that keep file order.
func InitialRanks(n int) []string {
	out := make([]string, n)
	prev := ""
	for i := range out {
		prev = RankBetween(prev, "")
		out[i] = prev
	}
	return out
}
