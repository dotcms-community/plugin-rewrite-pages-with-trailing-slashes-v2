# plugin-rewrite-pages-with-trailing-slashes

A dotCMS OSGi plugin that canonicalizes page requests with trailing slashes — either by
internally rewriting the URI (transparent to the browser) or by issuing a 301 redirect to
the slashless URL. Optionally extends the same canonicalization to URL-mapped detail pages.

## Why

When a visitor requests a dotCMS page URL with a trailing slash (e.g., `/about-us/`),
dotCMS may not resolve it to the page at `/about-us`, or may resolve both forms to the
same content. Both forms serving identical content creates duplicate-URL/SEO problems and
can cause subtle bugs with relative asset paths (for example, images served via `/dA/`
that resolve differently depending on the trailing slash).

This plugin gives you a single, configurable place to canonicalize trailing-slash URLs —
either silently or via a visible 301 redirect — across both regular HTML pages and
URL-mapped detail pages.

## Versions

- **2.3.0** — Adds optional per-site targeting via `TRAILING_SLASH_INCLUDE_SITES` (default: empty
  = all sites). When set to a comma-separated list of site hostnames, the plugin only canonicalizes
  requests on those sites and is a no-op on every other site served by the instance. The check runs
  against the request's already-resolved Host, so it adds no extra lookup, and the parsed allowlist
  is cached and rebuilt only when the property changes — no per-request CSV parsing. No breaking
  config changes: with the flag unset, behavior is identical to 2.2.0 (acts on all sites). Matching
  is case-insensitive and keyed on the canonical hostname, so one entry covers all of a site's
  aliases.
- **2.2.0** — Adds optional folder index-page canonicalization via
  `TRAILING_SLASH_INCLUDE_INDEX_PAGES` (default `false`). When enabled, folder URLs backed
  by an index page (e.g. `/experts/jane/`) are canonicalized to the slashless folder path,
  which dotCMS serves from the same index page. No breaking config changes: with the flag
  unset, folders keep their trailing slash exactly as in 2.1.0. Integrates with the negative
  cache (folders left alone are still cached) and the GET/HEAD redirect gate.
- **2.1.0** — Production hardening. No breaking config changes; safer defaults under load.
  - 301 redirects are now method-gated to GET/HEAD; non-idempotent methods (POST/PUT/
    DELETE/PATCH) fall through so request bodies aren't dropped by the browser's 301→GET
    conversion.
  - Adds a bounded in-memory negative cache (10k entries × 5-minute TTL) so crawler/bot
    traffic on bogus paths short-circuits before the identifier / vanity-url / url-map
    lookups.
  - Replaces redundant URL-map pattern scans with a single
    `CMSUrlUtil.resolvePageAssetSubtype` call, removing per-request work that previously
    ran even when `TRAILING_SLASH_INCLUDE_URL_MAPS` was off.
  - Drops `Cache-Control: no-cache` from the 301 response so browsers and CDNs can cache
    the canonical redirect (the SEO/perf reason for canonicalizing in the first place).
  - Lookup failures are now logged at WARN (throttled) + DEBUG instead of being silently
    swallowed.
- **2.0.0** — Source code restructured into a standard Maven project layout. Functionally
  identical to 0.3.1; version bumped to reflect the new release line.
- **0.3.1** — Fix for URL-mapped page detection: replaces overly-aggressive
  `amISomething` short-circuit with a targeted folder/file/vanity guard so URL-mapped
  detail pages are correctly canonicalized.
- **0.3** — Adds `redirect` mode, optional URL-map detection, query-string preservation,
  and protections against dotCMS internal/admin paths.
- **0.2** — Original. Rewrite-only, HTML pages only.

v2.0.0 is backward-compatible with all prior versions by default: with no Config
properties set, it behaves identically to v0.2 (rewrite mode on path-based HTML pages
only).

## How It Works

The plugin registers a `WebInterceptor` that runs first in the dotCMS filter chain. For
requests whose URI ends in `/` (and is not the site root or a dotCMS internal path), it:

1. Skips the request if the URI resolves to a file asset or vanity URL (these are resource
   types where a trailing slash is the legitimate canonical form). Folders are also skipped
   *unless* `TRAILING_SLASH_INCLUDE_INDEX_PAGES` is enabled and the folder is backed by an
   index page — see that property below.
2. Looks up the path *without* the trailing slash.
3. If the slashless path resolves to a page (regular HTMLPAGE, or — when opted in — a
   URL-mapped detail page or a folder index page), applies the configured mode:
   - **rewrite** — sets the request URI override; dotCMS resolves the page normally and
     the browser URL stays as the visitor typed it.
   - **redirect** — for GET/HEAD requests, sets the response status (301 by default) and
     the `Location` header (slashless URL plus any original query string), then returns
     `SKIP_NO_CHAIN` to stop the dotCMS interceptor loop. Body length is set to zero so
     no downstream filter writes content. Non-GET/HEAD requests fall through to dotCMS's
     native trailing-slash handling so request bodies are preserved.

## Configuration

The plugin reads five configuration properties at request time. None are required —
defaults reproduce v0.2 behavior. Properties can be set via:

- The dotCMS Cloud **Config Overrides** UI (System → Configuration → Config Overrides),
  where keys are stored with a `DOT_` prefix.
- A `dotmarketing-config-ext.properties` override file (self-hosted installs).
- Environment variables on the dotCMS process (e.g., `DOT_TRAILING_SLASH_MODE=redirect`).

dotCMS resolves all three forms automatically — the plugin code looks up
`TRAILING_SLASH_MODE` and dotCMS internally checks both that key and `DOT_TRAILING_SLASH_MODE`.

Property changes take effect on the next request; no restart is needed.

### `TRAILING_SLASH_MODE`

Controls *how* a trailing-slash request gets canonicalized when the plugin decides to act.

| Value | Behavior |
|---|---|
| `rewrite` *(default)* | The plugin sets a request attribute (`CMS_FILTER_URI_OVERRIDE`) that tells dotCMS to resolve the page using the slashless URI. The visitor's browser URL stays exactly as they typed it (`/about-us/`), but dotCMS serves the content from `/about-us`. **No HTTP redirect is sent.** This is invisible to the visitor. |
| `redirect` | The plugin sends an HTTP 301 (Moved Permanently) response with a `Location:` header pointing to the slashless URL. The visitor's browser follows the redirect, and the address bar updates to show the slashless URL (`/about-us`). Any query string the visitor sent is preserved on the Location header. |

**When to choose `rewrite`:** you want a strictly internal fix and don't want to change
what URLs visitors see. Search engines may still index both `/about-us/` and `/about-us`
as separate URLs, so this mode does not solve duplicate-URL SEO issues on its own — you'd
need a `<link rel="canonical">` tag on the page to do that.

> **Analytics caveat for `rewrite` mode.** Page-visit tracking inside `CMSFilter`
> reads the original request URI directly (not the override), so dotCMS analytics will
> record `/about-us` and `/about-us/` as two distinct page views even though they
> resolve to the same content. If consolidated analytics matter to you, prefer `redirect`
> mode.

**When to choose `redirect`:** you want a visible canonical URL, you want search engines
to consolidate ranking signals on the slashless form, your pages have relative asset
references (e.g., `<img src="hero.jpg">` resolving against `/page/` vs `/page` produces
different absolute URLs) that break under transparent rewriting, or you want page-visit
analytics to count `/page` and `/page/` as the same page (see analytics caveat above).

### `TRAILING_SLASH_INCLUDE_URL_MAPS`

Controls *what kinds of pages* the plugin acts on.

| Value | Behavior |
|---|---|
| `false` *(default)* | The plugin only canonicalizes path-based HTML pages — pages that exist as a dotCMS Identifier at a specific path (e.g., `/about-us` is an HTMLPAGE in the asset tree). URL-mapped detail pages are left alone. This matches v0.2 behavior. |
| `true` | The plugin also canonicalizes URL-mapped detail pages — pages where the URL is matched against a URL Map pattern on a content type (e.g., a Blog content type with URL Map Pattern `/blog/{urlTitle}`). The plugin uses dotCMS's URL Map API to detect these and canonicalize the slashed form. |

**When to leave this `false`:** you have URL-mapped content where the trailing slash is
meaningful, or you only need to canonicalize regular pages.

**When to set this `true`:** dotCMS resolves both `/blog/post-name` and `/blog/post-name/`
to the same URL-mapped contentlet (this is built-in dotCMS behavior — its URL Map matching
is trailing-slash-insensitive), and you want one canonical form.

### `TRAILING_SLASH_INCLUDE_INDEX_PAGES`

Controls whether the plugin canonicalizes **folder URLs that are backed by an index page**.

| Value | Behavior |
|---|---|
| `false` *(default)* | Folders are left alone — the trailing slash is treated as the canonical form for a folder. This matches v2.1.0 and earlier behavior. |
| `true` | When a slashed URL resolves to a folder *and* that folder contains an index page (a page asset at `<folder>/index`, or whatever your `CMS_INDEX_PAGE` is set to), the plugin canonicalizes it to the slashless folder path. For example `/expert-insights/jane-doe/` is canonicalized to `/expert-insights/jane-doe`, which dotCMS serves from the same index page. Folders *without* an index page (e.g. asset-listing folders) are still left untouched — there is no canonical page to redirect them to. |

**Why this is a separate flag from `INCLUDE_URL_MAPS`:** the two cover different resource
types with different risk profiles. URL-mapped detail pages are trailing-slash-insensitive
in dotCMS by design, so canonicalizing them is low-risk. A folder's trailing slash is
normally its *legitimate* canonical form, so stripping it is a more opinionated change that
many sites do not want. Keeping the flags separate lets you enable one without the other.

**No redirect-loop risk.** The plugin only acts on URIs that end in `/`. It canonicalizes
`/folder/` to `/folder` (no trailing slash), so the follow-up request to `/folder` is a
no-op for the plugin and is served by dotCMS from the folder's index page. This was verified
against live content: both `/folder` and `/folder/` return `200`, and the slashless form
does not bounce back to add the slash.

> **Section roots.** Top-level section folders (e.g. `/home-loans/`, `/car-loans/`) are
> also folder index pages, so enabling this flag canonicalizes them too (`/home-loans/` →
> `/home-loans`). If you need to *preserve* the trailing slash on specific section roots
> while canonicalizing deeper index pages, that requires a path-exclusion list, which this
> version does not yet implement — open a follow-up if you need it.

### `TRAILING_SLASH_REDIRECT_STATUS`

| Value | Behavior |
|---|---|
| `301` *(default)* | Permanent redirect. Browsers and search engines cache 301s aggressively (often forever, in Chrome's case). Search engines treat the redirect target as the canonical URL for ranking purposes. |
| `302` | Temporary redirect. Useful while testing a redirect rule — browsers won't cache the 302 across sessions, so you can iterate without polluting client caches. Search engines do not transfer ranking signals through a 302. |
| Any other valid 3xx code | Sent as-is. Use only if you have a specific reason. |

This setting only applies when `TRAILING_SLASH_MODE=redirect`. It is ignored in rewrite
mode (no HTTP redirect is sent).

### `TRAILING_SLASH_INCLUDE_SITES`

Controls *which sites* the plugin acts on. The plugin runs at the instance level, so by default it
canonicalizes trailing-slash URLs on **every** site the instance serves. In a multi-site instance
where only some sites want this behavior, use this property to scope it.

| Value | Behavior |
|---|---|
| *empty / unset* *(default)* | The plugin acts on **all sites** served by the instance. This matches 2.2.0 and earlier behavior. |
| Comma-separated hostnames | The plugin acts **only** on the listed sites (e.g. `www.magicpak.com,www.example.com`). Every other site is left completely untouched — no rewrite, no redirect. |

Matching is **case-insensitive** and keyed on the site's **canonical hostname**, which dotCMS
resolves from whatever alias the visitor requested. That means a single entry (`www.magicpak.com`)
covers all of that site's aliases — you list the site once, not every alias.

**Performance:** the site check runs against the Host that dotCMS has already resolved for the
request, so it adds no extra API or database lookup. The allowlist is parsed once and cached,
rebuilt only when the property value changes, so there is no per-request CSV parsing. When the
property is unset the check short-circuits immediately, so sites that don't use the feature pay
nothing.

**When to leave this unset:** the instance serves a single site, or you want the behavior on every
site.

**When to set it:** you have multiple sites on one instance and only some of them should have their
trailing-slash URLs canonicalized.

### Configuration combinations and their effects

| `MODE` | `INCLUDE_URL_MAPS` | What happens to `/about-us/` (HTML page) | What happens to `/blog/post-name/` (URL-mapped) |
|---|---|---|---|
| `rewrite` (default) | `false` (default) | Internally rewritten; URL stays `/about-us/`; serves `/about-us` content | Untouched; dotCMS resolves it via URL Map |
| `rewrite` | `true` | Internally rewritten; URL stays `/about-us/`; serves `/about-us` content | Internally rewritten; URL stays `/blog/post-name/`; serves `/blog/post-name` content |
| `redirect` | `false` | 301 → `/about-us` | Untouched; dotCMS resolves it via URL Map |
| `redirect` | `true` | 301 → `/about-us` | 301 → `/blog/post-name` |

### What happens to a folder index page (`/experts/jane/`)

`INCLUDE_INDEX_PAGES` is independent of `INCLUDE_URL_MAPS`:

| `MODE` | `INCLUDE_INDEX_PAGES` | What happens to `/experts/jane/` (folder with index page) |
|---|---|---|
| `rewrite` or `redirect` | `false` (default) | Untouched; folder keeps its trailing slash |
| `rewrite` | `true` | Internally rewritten; URL stays `/experts/jane/`; serves `/experts/jane` content |
| `redirect` | `true` | 301 → `/experts/jane` |

### Setting properties — example

In the Config Overrides UI, add:

```
DOT_TRAILING_SLASH_MODE=redirect
DOT_TRAILING_SLASH_INCLUDE_URL_MAPS=true
DOT_TRAILING_SLASH_INCLUDE_INDEX_PAGES=true
```

To scope the plugin to specific sites, add (comma-separated, no spaces required around commas):

```
DOT_TRAILING_SLASH_INCLUDE_SITES=www.magicpak.com,www.example.com
```

To roll back to v0.2 behavior at any time, delete the keys (or set
`DOT_TRAILING_SLASH_MODE=rewrite`, `DOT_TRAILING_SLASH_INCLUDE_URL_MAPS=false`, and
`DOT_TRAILING_SLASH_INCLUDE_INDEX_PAGES=false`). The plugin remains active but will only do
silent rewrites on path-based pages, exactly as v0.2 did.

## What It Leaves Alone

The interceptor is a no-op for:

- Any site not listed in `TRAILING_SLASH_INCLUDE_SITES`, when that property is set.
- The site root (`/`).
- dotCMS internal/admin paths (`/api/*`, `/dotAdmin/*`, `/c/*`, `/dwr/*`, `/dA/*`,
  `/contentAsset/*`, `/edit-mode-*`, etc. — uses the same exclusion list as the Vanity
  URL filter).
- File assets and vanity-URL targets that legitimately end in `/`.
- Folders — *unless* `TRAILING_SLASH_INCLUDE_INDEX_PAGES` is enabled and the folder is
  backed by an index page.
- Folders that have no index page (e.g. asset-listing folders), even with
  `TRAILING_SLASH_INCLUDE_INDEX_PAGES` enabled.
- Paths where the slashless form does not resolve to a page.
- Requests where URL-map matching would apply but `TRAILING_SLASH_INCLUDE_URL_MAPS` is
  off (default).

## Production notes

- **Negative cache.** The interceptor keeps a bounded in-memory map of `(host, language,
  slashlessUri)` tuples it has already determined are not canonical pages. Crawler/bot
  traffic on bogus paths short-circuits on the second hit, never touching the identifier
  or vanity-URL caches. Tuning is hardcoded at 10k entries × 5-minute TTL — long enough
  to absorb sustained scraping, short enough that newly-published pages start being
  canonicalized within five minutes of going live. A folder that is cached as "not
  canonical" while `TRAILING_SLASH_INCLUDE_INDEX_PAGES` is off will keep short-circuiting
  for up to the TTL after the flag is turned on, then self-heal.
- **`STRIP_TRAILING_SLASH_FROM_PAGES` interplay.** dotCMS core normalizes trailing
  slashes inside its page-asset lookup when the `STRIP_TRAILING_SLASH_FROM_PAGES`
  Config property is enabled (default `true`). That means non-GET requests to slashed
  URLs (which this plugin deliberately does not redirect) still resolve correctly via
  dotCMS's native handling. If you have disabled `STRIP_TRAILING_SLASH_FROM_PAGES`, be
  aware that POST/PUT/DELETE/PATCH requests to slashed URLs will not be rewritten or
  redirected by this plugin and will be served by dotCMS as-is.
- **Logging.** Lookup failures (identifier API, vanity-URL API, language resolution)
  are logged at WARN with throttling (one warn per minute per failure site) and at
  DEBUG with full stack trace. To get the full stack on every failure, enable DEBUG
  for `com.dotcms.trailingslashes.TrailingSlashInterceptor`.

## Building

Requires Java 11+ and Maven.

```sh
mvn clean package
```

The plugin bundle JAR is written to `target/plugin-rewrite-trailing-slashes-2.3.0.jar`.

## Installation

Upload the bundle JAR via the dotCMS UI (`CMS Admin → Plugins → Upload Plugin`), or copy
it directly into the Felix OSGi container at `dotCMS/felix/load`.

After install, verify in the dotCMS log that the interceptor registered:

```
INFO  trailingslashes.Activator: Registered TrailingSlashInterceptor
```

## Uninstallation

Undeploy via the dotCMS UI (`CMS Admin → Plugins → Undeploy`), or remove the bundle JAR
from `dotCMS/felix/load`.

## Compatibility

Built against dotCMS core `26.06.22-02`. Requires Java 11+. Should work on other dotCMS
versions; if you build against a different version, update the `<dotcms-core>` dependency
version in `pom.xml`.
