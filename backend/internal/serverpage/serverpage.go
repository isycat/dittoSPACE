// Package serverpage is the shared look of the few pages the backend renders
// itself (/pair, /oauth/authorize): the dittoSPACE wordmark on top, then a
// centred card with a "what connects → dittoSPACE" row, a title, and one big
// Approve button (owner 2026-12-15 14:51: "chunky one ... nice title at top").
// Colours are the web app's (web/src/jsMain/resources/css/tokens.css), dark
// and light; the font comes from the web app on the same origin. No scripts.
//
// Use: Header(w, formTargets), then execute a template parsed with Page that
// starts with {{template "head" .Title}}, then {{template "applink"}} or
// {{template "pclink"}}, and ends with {{template "foot"}}.
//
// Classes for page bodies: h1, p, .box (selected item, with an svg and
// <b>/<span>), .err, label + select/input, .acts with .btn / .btn.fill,
// details/summary, .fine.
package serverpage

import (
	"html/template"
	"net/http"
)

// LogoSVG is the [ ] mark (same as LOGO_SVG in web/src/jsMain/kotlin/.../ui/Kit.kt).
const LogoSVG = `<svg viewBox="0 0 24 24" aria-hidden="true" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"><path class="bl" d="M9 4.5H5.5v15H9"/><path class="br" d="M15 4.5h3.5v15H15"/></svg>`

const css = `
:root{--pri:#bcb1f1;--on-pri:#1f1650;--pri-c:#322e63;--bg:#111118;--card:#1d1c28;--high:#2b2a3a;--on:#ecebf5;--var:#a9a7c1;--outline:#76748d;--err-c:#5c1a24;--on-err-c:#ffd9de;--glow:#322e6380;--spring:cubic-bezier(.34,1.56,.64,1)}
@media (prefers-color-scheme:light){:root{--pri:#5d50a8;--on-pri:#fff;--pri-c:#e5deff;--bg:#fcf8ff;--card:#f0ecf6;--high:#e5e0eb;--on:#1c1b22;--var:#48454f;--outline:#79767f;--err-c:#ffdad6;--on-err-c:#410002;--glow:#e5deff}}
*{box-sizing:border-box}
html,body{height:100%}
body{margin:0;min-height:100dvh;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:24px;padding:32px 16px;color:var(--on);
background:radial-gradient(60rem 32rem at 50% -8rem,var(--glow),transparent) no-repeat var(--bg);font:16px/24px "Roboto Flex",Roboto,"Segoe UI Variable","Segoe UI",system-ui,sans-serif}
.wm{display:flex;align-items:center;gap:10px;font-size:22px;line-height:28px;letter-spacing:.01em;color:var(--on)}
.wm svg{width:30px;height:30px;color:var(--pri)}
.wm svg .bl{transform:translateX(-2.6px)}.wm svg .br{transform:translateX(2.6px)}
.wm b{font-weight:700;color:var(--pri)}
main{width:100%;max-width:440px;min-width:0;padding:36px 32px 28px;border-radius:32px;background:var(--card);text-align:center;animation:in .55s var(--spring) both}
@keyframes in{from{opacity:0;transform:scale(.94) translateY(12px)}}
.link{display:flex;align-items:center;justify-content:center;gap:12px;margin-bottom:24px}
.tile{display:grid;place-items:center;width:64px;height:64px;border-radius:22px;background:var(--high);color:var(--on)}
.tile.ds{background:var(--pri-c);color:var(--pri)}
.tile svg{width:32px;height:32px}
.dots{width:36px;height:4px;background:radial-gradient(circle,var(--outline) 2px,transparent 2.5px) 0 0/12px 4px}
main svg{fill:none;stroke:currentColor;stroke-width:2;stroke-linecap:round;stroke-linejoin:round}
h1{margin:0 0 8px;font-size:28px;line-height:36px;font-weight:600;overflow-wrap:anywhere;text-wrap:balance}
p{margin:0;color:var(--var);text-wrap:pretty;overflow-wrap:anywhere}
form{margin:0}
.box{display:flex;align-items:center;gap:16px;margin-top:24px;padding:16px 20px;border-radius:20px;background:var(--high);text-align:left}
.box svg{flex:none;width:24px;height:24px;color:var(--pri)}
.box b{display:block;font-weight:600;overflow-wrap:anywhere}
.box span{display:block;font-size:14px;line-height:20px;color:var(--var)}
.err{margin-top:24px;padding:12px 16px;border-radius:16px;background:var(--err-c);color:var(--on-err-c);font-size:14px;line-height:20px}
label{display:block;margin:16px 0 8px 4px;text-align:left;font-size:14px;line-height:20px;font-weight:500;color:var(--var)}
select,input{width:100%;height:56px;padding:0 16px;border:1px solid var(--outline);border-radius:16px;background-color:transparent;color:inherit;font:inherit}
select{appearance:none;padding-right:48px;cursor:pointer;background:url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 24 24' fill='none' stroke='%238f8ca6' stroke-width='2' stroke-linecap='round' stroke-linejoin='round'%3E%3Cpath d='m6 9 6 6 6-6'/%3E%3C/svg%3E") no-repeat right 16px center/20px}
option{background:var(--card);color:var(--on)}
.acts{display:grid;gap:4px;margin-top:24px}
details+.acts{margin-top:8px}
details[open]+.acts{margin-top:24px}
.fine+.fine{margin-top:4px}
.btn{display:flex;align-items:center;justify-content:center;width:100%;min-height:48px;padding:0 24px;border:0;border-radius:28px;background:none;color:var(--pri);font:inherit;font-weight:600;text-decoration:none;cursor:pointer;transition:border-radius .25s var(--spring),background-color .15s,filter .15s}
.btn.fill{min-height:56px;background:var(--pri);color:var(--on-pri)}
.btn:hover{background-color:color-mix(in srgb,var(--pri) 10%,transparent)}
.btn.fill:hover{background-color:var(--pri);filter:brightness(1.06)}
.btn:active{border-radius:16px}
details{margin-top:8px}
summary{display:inline-block;padding:8px 12px;border-radius:16px;color:var(--pri);font-size:14px;line-height:20px;font-weight:500;cursor:pointer;list-style:none}
summary::-webkit-details-marker{display:none}
summary:hover{background:color-mix(in srgb,var(--pri) 10%,transparent)}
:focus-visible{outline:3px solid var(--pri);outline-offset:2px}
.fine{margin-top:16px;font-size:12px;line-height:16px}
@media (max-width:479px){main{padding:28px 20px 20px;border-radius:28px}}
@media (prefers-reduced-motion:reduce){*{animation:none!important;transition:none!important}}
`

const (
	dsTile  = `<div class="tile ds"><svg viewBox="0 0 24 24" role="img" aria-label="dittoSPACE"><path d="M9 5H5.5v14H9M15 5h3.5v14H15"/></svg></div>`
	appTile = `<div class="tile"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="m5 8 4 4-4 4M12 16h7"/></svg></div>`
	pcTile  = `<div class="tile"><svg viewBox="0 0 24 24" aria-hidden="true"><rect x="3" y="4" width="18" height="12" rx="2"/><path d="M8 20h8M12 16v4"/></svg></div>`
	favicon = `data:image/svg+xml,%3Csvg%20xmlns%3D%22http%3A//www.w3.org/2000/svg%22%20viewBox%3D%220%200%2032%2032%22%3E%3Cpath%20d%3D%22M13%208H9v16h4M19%208h4v16h-4%22%20fill%3D%22none%22%20stroke%3D%22%23BCB1F1%22%20stroke-width%3D%223%22%20stroke-linecap%3D%22round%22%20stroke-linejoin%3D%22round%22/%3E%3C/svg%3E`
)

// Base holds the "head", "applink", "pclink" and "foot" templates.
var Base = template.Must(template.New("base").Parse(`{{define "head"}}<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<meta name="color-scheme" content="dark light"><title>{{.}} · dittoSPACE</title>
<link rel="icon" href="` + favicon + `"><link rel="stylesheet" href="/css/font.css">
<style>` + css + `</style></head><body>
<div class="wm">` + LogoSVG + `<span>ditto<b>SPACE</b></span></div>
<main>{{end}}
{{define "applink"}}<div class="link">` + appTile + `<div class="dots"></div>` + dsTile + `</div>{{end}}
{{define "pclink"}}<div class="link">` + pcTile + `<div class="dots"></div>` + dsTile + `</div>{{end}}
{{define "foot"}}</main></body></html>{{end}}`))

// Header sets the headers every server page sends.
func Header(w http.ResponseWriter, formTargets string) {
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Frame-Options", "DENY")
	w.Header().Set("Referrer-Policy", "no-referrer")
	w.Header().Set("Content-Security-Policy", "default-src 'none'; style-src 'self' 'unsafe-inline'; font-src 'self' data:; img-src 'self' data: https:; form-action 'self' "+formTargets+"; base-uri 'none'; frame-ancestors 'none'")
}

// Page parses a page template with access to the Base templates.
func Page(name, body string) *template.Template {
	return template.Must(template.Must(Base.Clone()).New(name).Parse(body))
}
