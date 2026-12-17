// Package killswitch is the bill guard behind the budget (spec §10):
// Cloud Billing budget → Pub/Sub → push to this handler.
//
//   - cost ≥ 50 % of budget: soft stop. The backend's Cloud Run ingress is
//     set to internal only, so all outside traffic stops and nothing is
//     deleted (spec R24). The owner turns it back on.
//   - cost ≥ 100 %: dittoSPACE is fully stopped: ingress internal and the
//     public invoker grant (allUsers → roles/run.invoker) removed from the
//     backend service. Billing stays attached: the GCP project may host
//     other services the owner keeps running (owner ruling 2026-12-15 12:11).
//     Nothing is deleted. Budget notifications lag behind cost, so the cap is
//     not guaranteed [V: https://docs.cloud.google.com/billing/docs/how-to/disable-billing-with-notifications].
//
// Simulate mode (default on) logs what it would do and changes nothing.
package killswitch

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"strings"
	"time"
)

// Budget notification payload fields used here [V: same page reads
// costAmount and budgetAmount from the decoded message].
type Notification struct {
	BudgetDisplayName string  `json:"budgetDisplayName"`
	CostAmount        float64 `json:"costAmount"`
	BudgetAmount      float64 `json:"budgetAmount"`
	CurrencyCode      string  `json:"currencyCode"`
}

type Config struct {
	Project  string // project id
	Region   string // region of the backend service
	Service  string // backend Cloud Run service name
	Budget   string // only act on this budget display name
	Simulate bool
	SoftStop float64 // ratio, default 0.5
	HardStop float64 // ratio, default 1.0
	// FirestoreDB is the named Firestore database whose rules the hard stop
	// replaces with deny-all (spec §10). Empty skips that step.
	FirestoreDB string
}

type Handler struct {
	Cfg   Config
	HTTP  *http.Client
	Token func(ctx context.Context) (string, error)
	Log   *slog.Logger
	Now   func() time.Time
	// API base URLs (tests override).
	RunAPI, BillingAPI, RulesAPI, FirestoreAPI string
}

func (h *Handler) log() *slog.Logger {
	if h.Log != nil {
		return h.Log
	}
	return slog.Default()
}

func (h *Handler) client() *http.Client {
	if h.HTTP != nil {
		return h.HTTP
	}
	return &http.Client{Timeout: 20 * time.Second}
}

// ServeHTTP takes a Pub/Sub push request. The service must not allow
// unauthenticated calls; Cloud Run checks the push subscription's OIDC token.
func (h *Handler) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if r.Method != "POST" {
		http.Error(w, "POST only", 405)
		return
	}
	var push struct {
		Message struct {
			Data string `json:"data"`
		} `json:"message"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 64<<10)).Decode(&push); err != nil {
		http.Error(w, "bad push body", 400) // Pub/Sub retries non-2xx; a bad body never gets better
		return
	}
	raw, err := base64.StdEncoding.DecodeString(push.Message.Data)
	if err != nil {
		w.WriteHeader(204)
		return
	}
	var n Notification
	if err := json.Unmarshal(raw, &n); err != nil {
		h.log().Warn("killswitch: not a budget notification")
		w.WriteHeader(204)
		return
	}
	if err := h.Act(r.Context(), n); err != nil {
		h.log().Error("killswitch: action failed", "err", err)
		http.Error(w, "action failed", 500) // retried by Pub/Sub
		return
	}
	w.WriteHeader(204)
}

// Act decides and performs the action for one notification.
func (h *Handler) Act(ctx context.Context, n Notification) error {
	c := h.Cfg
	if c.Budget != "" && n.BudgetDisplayName != c.Budget {
		h.log().Info("killswitch: other budget, ignored", "budget", n.BudgetDisplayName)
		return nil
	}
	if n.BudgetAmount <= 0 {
		return nil
	}
	soft, hard := c.SoftStop, c.HardStop
	if soft == 0 {
		soft = 0.5
	}
	if hard == 0 {
		hard = 1.0
	}
	ratio := n.CostAmount / n.BudgetAmount
	h.log().Info("killswitch: budget notification", "cost", n.CostAmount, "budget", n.BudgetAmount, "ratio", ratio, "simulate", c.Simulate)
	if c.FirestoreDB != "" {
		if err := h.recordSpend(ctx, n); err != nil {
			// Best effort: never prevent softStop / hardStop from running.
			h.log().Warn("killswitch: record spend failed", "err", err)
		}
	}
	if ratio >= soft {
		if err := h.softStop(ctx); err != nil {
			return err
		}
	}
	if ratio >= hard {
		if err := h.hardStop(ctx); err != nil {
			return err
		}
		return h.lockFirestore(ctx)
	}
	return nil
}

func (h *Handler) do(ctx context.Context, method, url string, body any) error {
	return h.doJSON(ctx, method, url, body, nil)
}

func (h *Handler) doJSON(ctx context.Context, method, url string, body, out any) error {
	tok, err := h.Token(ctx)
	if err != nil {
		return err
	}
	var rd io.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rd = bytes.NewReader(b)
	}
	req, _ := http.NewRequestWithContext(ctx, method, url, rd)
	req.Header.Set("Authorization", "Bearer "+tok)
	req.Header.Set("Content-Type", "application/json")
	resp, err := h.client().Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode/100 != 2 {
		msg, _ := io.ReadAll(io.LimitReader(resp.Body, 1024))
		return fmt.Errorf("%s %s: HTTP %d %s", method, url, resp.StatusCode, strings.TrimSpace(string(msg)))
	}
	if out != nil {
		return json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(out)
	}
	return nil
}

// softStop sets ingress to internal only (Cloud Run Admin API v2,
// services.patch with update_mask=ingress).
func (h *Handler) softStop(ctx context.Context) error {
	base := h.RunAPI
	if base == "" {
		base = "https://run.googleapis.com"
	}
	u := fmt.Sprintf("%s/v2/projects/%s/locations/%s/services/%s?update_mask=ingress", base, h.Cfg.Project, h.Cfg.Region, h.Cfg.Service)
	if h.Cfg.Simulate {
		h.log().Warn("killswitch SIMULATE: would set ingress internal", "service", h.Cfg.Service)
		return nil
	}
	h.log().Warn("killswitch: soft stop, ingress internal", "service", h.Cfg.Service)
	return h.do(ctx, "PATCH", u, map[string]string{"ingress": "INGRESS_TRAFFIC_INTERNAL_ONLY"})
}

// hardStop removes allUsers from roles/run.invoker on the backend service
// (Cloud Run Admin API v2 getIamPolicy / setIamPolicy). Ingress is already
// internal from softStop, which always runs first.
func (h *Handler) hardStop(ctx context.Context) error {
	base := h.RunAPI
	if base == "" {
		base = "https://run.googleapis.com"
	}
	svc := fmt.Sprintf("%s/v2/projects/%s/locations/%s/services/%s", base, h.Cfg.Project, h.Cfg.Region, h.Cfg.Service)
	if h.Cfg.Simulate {
		h.log().Warn("killswitch SIMULATE: would remove public access", "service", h.Cfg.Service)
		return nil
	}
	var pol struct {
		Bindings []struct {
			Role    string   `json:"role"`
			Members []string `json:"members"`
		} `json:"bindings"`
		Etag    string `json:"etag,omitempty"`
		Version int    `json:"version,omitempty"`
	}
	if err := h.doJSON(ctx, "GET", svc+":getIamPolicy", nil, &pol); err != nil { // v2 getIamPolicy is GET
		return err
	}
	changed := false
	for i, b := range pol.Bindings {
		if b.Role != "roles/run.invoker" {
			continue
		}
		var keep []string
		for _, m := range b.Members {
			if m == "allUsers" || m == "allAuthenticatedUsers" {
				changed = true
				continue
			}
			keep = append(keep, m)
		}
		pol.Bindings[i].Members = keep
	}
	if !changed {
		h.log().Info("killswitch: public access already removed", "service", h.Cfg.Service)
		return nil
	}
	var nb []any
	for _, b := range pol.Bindings {
		if len(b.Members) > 0 {
			nb = append(nb, b)
		}
	}
	h.log().Warn("killswitch: hard stop, public access removed", "service", h.Cfg.Service)
	return h.doJSON(ctx, "POST", svc+":setIamPolicy", map[string]any{
		"policy": map[string]any{"bindings": nb, "etag": pol.Etag, "version": pol.Version},
	}, nil)
}

// MetadataToken gets the service account token on Cloud Run.
func MetadataToken(ctx context.Context) (string, error) {
	req, _ := http.NewRequestWithContext(ctx, "GET", "http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/token", nil)
	req.Header.Set("Metadata-Flavor", "Google")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	var t struct {
		AccessToken string `json:"access_token"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&t); err != nil || t.AccessToken == "" {
		return "", fmt.Errorf("metadata token: %v", err)
	}
	return t.AccessToken, nil
}

// recordSpend writes the latest budget figure to Firestore sys/spend so the
// Overview and Settings screens can show real monthly spend without polling
// Cloud Billing. Uses the Firestore REST API to keep zero extra dependencies.
func (h *Handler) recordSpend(ctx context.Context, n Notification) error {
	base := h.FirestoreAPI
	if base == "" {
		base = "https://firestore.googleapis.com"
	}
	now := time.Now().UTC()
	if h.Now != nil {
		now = h.Now().UTC()
	}
	u := fmt.Sprintf("%s/v1/projects/%s/databases/%s/documents/sys/spend", base, h.Cfg.Project, h.Cfg.FirestoreDB)
	doc := map[string]any{
		"fields": map[string]any{
			"cost_amount":   map[string]any{"doubleValue": n.CostAmount},
			"budget_amount": map[string]any{"doubleValue": n.BudgetAmount},
			"currency":      map[string]any{"stringValue": strings.ToUpper(strings.TrimSpace(n.CurrencyCode))},
			"budget_name":   map[string]any{"stringValue": n.BudgetDisplayName},
			"updated_at":    map[string]any{"timestampValue": now.Format(time.RFC3339)},
		},
	}
	return h.do(ctx, "PATCH", u, doc)
}

// DenyAllRules replaces the Firestore rules at the hard stop: no client can
// read or write, so web clients cause no Firestore cost. The Admin SDK (the
// backend) ignores rules, but its public access is already removed.
const DenyAllRules = `rules_version = '2';
service cloud.firestore {
  match /databases/{db}/documents {
    match /{path=**} { allow read, write: if false; }
  }
}
`

// lockFirestore creates a deny-all ruleset and points the database's release
// at it (Firebase Rules API v1: projects.rulesets.create, then
// projects.releases.patch [V: https://firebase.google.com/docs/reference/rules/rest]).
// The release of a named database is "cloud.firestore/<db>" [V: Terraform's
// google_firebaserules_release example; same name as deploy/CLOUDRUN.md step 4b].
// The patch body {release:{name,rulesetName}} is [I] from firebase-tools.
// Restore: re-release deploy/firestore.rules (CLOUDRUN.md "Restore").
func (h *Handler) lockFirestore(ctx context.Context) error {
	db := h.Cfg.FirestoreDB
	if db == "" {
		return nil
	}
	if h.Cfg.Simulate {
		h.log().Warn("killswitch SIMULATE: would lock Firestore rules", "database", db)
		return nil
	}
	base := h.RulesAPI
	if base == "" {
		base = "https://firebaserules.googleapis.com"
	}
	proj := "projects/" + h.Cfg.Project
	rel := proj + "/releases/cloud.firestore/" + db
	// Budget alerts repeat several times a day; skip if already locked so
	// rulesets do not pile up.
	var cur struct {
		RulesetName string `json:"rulesetName"`
	}
	if err := h.doJSON(ctx, "GET", base+"/v1/"+rel, nil, &cur); err == nil && cur.RulesetName != "" {
		var have struct {
			Source struct {
				Files []struct {
					Content string `json:"content"`
				} `json:"files"`
			} `json:"source"`
		}
		if h.doJSON(ctx, "GET", base+"/v1/"+cur.RulesetName, nil, &have) == nil && len(have.Source.Files) == 1 && have.Source.Files[0].Content == DenyAllRules {
			h.log().Info("killswitch: Firestore rules already deny-all", "database", db)
			return nil
		}
	}
	var rs struct {
		Name string `json:"name"`
	}
	if err := h.doJSON(ctx, "POST", base+"/v1/"+proj+"/rulesets", map[string]any{
		"source": map[string]any{"files": []map[string]string{{"name": "firestore.rules", "content": DenyAllRules}}},
	}, &rs); err != nil {
		return err
	}
	if rs.Name == "" {
		return fmt.Errorf("rulesets.create returned no name")
	}
	h.log().Warn("killswitch: hard stop, Firestore rules deny-all", "database", db, "ruleset", rs.Name)
	return h.do(ctx, "PATCH", base+"/v1/"+rel, map[string]any{
		"release": map[string]string{"name": rel, "rulesetName": rs.Name},
	})
}
