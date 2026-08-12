package com.dotcms.trailingslashes;

import com.dotcms.filters.interceptor.Result;
import com.dotcms.filters.interceptor.WebInterceptor;
import com.dotmarketing.beans.Host;
import com.dotmarketing.business.APILocator;
import com.dotmarketing.business.web.WebAPILocator;
import com.dotmarketing.filters.CMSFilter.IAmSubType;
import com.dotmarketing.filters.CMSUrlUtil;
import com.dotmarketing.filters.Constants;
import com.dotmarketing.portlets.languagesmanager.model.Language;
import com.dotmarketing.util.Config;
import com.dotmarketing.util.Logger;
import com.dotmarketing.util.UtilMethods;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.vavr.Tuple2;
import io.vavr.control.Try;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * Web interceptor that canonicalizes trailing-slash URLs on dotCMS pages.
 *
 * <p>Two operating modes, selected by the {@code TRAILING_SLASH_MODE} dotCMS Config property:</p>
 * <ul>
 *   <li><b>rewrite</b> (default) — internally overrides the request URI to the slashless form
 *       so dotCMS resolves the page; the browser URL is unchanged. This was the v0.2 behavior.</li>
 *   <li><b>redirect</b> — sends a 301 Moved Permanently to the slashless form. Query strings are
 *       preserved on the Location header; the response status + headers are set before
 *       returning {@link Result#SKIP_NO_CHAIN}, which stops dotCMS's interceptor loop. The
 *       outer servlet filter chain still runs, but {@code ContentLength=0} prevents any
 *       downstream body write from being committed. Non-GET/HEAD methods fall through to
 *       avoid losing request bodies on a 301→GET conversion.</li>
 * </ul>
 *
 * <p>Detection covers three kinds of "page":</p>
 * <ul>
 *   <li><b>Path-based HTML pages</b> — an Identifier exists at the slashless path and resolves to
 *       a contentlet whose {@link com.dotcms.contenttype.model.type.BaseContentType#HTMLPAGE}
 *       base type. (Backward-compatible with v0.2.)</li>
 *   <li><b>URL-mapped detail pages</b> — controlled by the {@code TRAILING_SLASH_INCLUDE_URL_MAPS}
 *       Config property (default: <b>false</b>, opt-in). When enabled, the slashless URI is
 *       checked against the URL Map API; if it matches a URL Map pattern the request is also
 *       canonicalized.</li>
 *   <li><b>Folder index pages</b> — controlled by the {@code TRAILING_SLASH_INCLUDE_INDEX_PAGES}
 *       Config property (default: <b>false</b>, opt-in). A folder URL such as {@code /experts/jane/}
 *       is normally left alone (a trailing slash is the canonical form for a folder). When this
 *       flag is enabled and the folder is backed by an index page (a page asset at
 *       {@code <folder>/<CMS_INDEX_PAGE>}), the slashed form is canonicalized to the slashless
 *       folder path — which dotCMS also serves from the same index page, so the redirect resolves
 *       cleanly and cannot loop (the slashless form does not end in {@code '/'}).</li>
 * </ul>
 *
 * <p>The interceptor is a no-op for the site root, dotCMS internal/admin paths, file assets,
 * vanity-URL targets, folders without an index page (or when index-page handling is off), and
 * anything that doesn't resolve to a page.</p>
 *
 * <p>Scope can be narrowed to specific sites with the {@code TRAILING_SLASH_INCLUDE_SITES} Config
 * property (default: empty = all sites). When set to a comma-separated list of site hostnames, the
 * interceptor is a no-op for every site not in the list. The check runs against the already-resolved
 * request Host, so it adds no extra lookup, and the parsed allowlist is cached until the property
 * changes.</p>
 */
public class TrailingSlashInterceptor implements WebInterceptor {

    /** Config property name controlling mode. Values: {@code rewrite}, {@code redirect}. */
    public static final String CONFIG_MODE = "TRAILING_SLASH_MODE";
    public static final String MODE_REWRITE = "rewrite";
    public static final String MODE_REDIRECT = "redirect";

    /** Config property: when true, also canonicalize slashed URL-mapped detail pages. */
    public static final String CONFIG_INCLUDE_URL_MAPS = "TRAILING_SLASH_INCLUDE_URL_MAPS";

    /**
     * Config property: when true, also canonicalize folder URLs that are backed by an index page.
     * Default false. When false, folders keep their trailing slash (the legacy behavior).
     */
    public static final String CONFIG_INCLUDE_INDEX_PAGES = "TRAILING_SLASH_INCLUDE_INDEX_PAGES";

    /** dotCMS Config key for the default index document name within a folder (default "index"). */
    private static final String CONFIG_CMS_INDEX_PAGE = "CMS_INDEX_PAGE";

    /** Config property: redirect status code. Defaults to 301 (Moved Permanently). */
    public static final String CONFIG_REDIRECT_STATUS = "TRAILING_SLASH_REDIRECT_STATUS";

    /**
     * Config property: comma-separated allowlist of site (host) names the plugin should act on.
     * When empty/unset (the default) the plugin acts on every site served by the instance —
     * backward compatible with 2.2.0 and earlier. When set, only requests whose resolved site
     * matches an entry (case-insensitive) are canonicalized; all other sites are left untouched.
     */
    public static final String CONFIG_INCLUDE_SITES = "TRAILING_SLASH_INCLUDE_SITES";

    private static final String NAME = "TrailingSlashInterceptor";

    /**
     * Cached parse of {@link #CONFIG_INCLUDE_SITES}. Splitting the CSV on every request would add
     * needless allocation to the hot path, so we parse it once and reuse the result until the raw
     * property value changes. {@code raw} is the last-seen unparsed property string; {@code sites}
     * is the lowercased set parsed from it ({@code null} means "no allowlist — act on all sites").
     * Publishing both fields together behind a single volatile reference keeps reads lock-free and
     * the pair internally consistent under concurrent access.
     */
    private static final class SiteAllowlist {
        final String raw;
        final Set<String> sites; // null == act on all sites
        SiteAllowlist(final String raw, final Set<String> sites) {
            this.raw = raw;
            this.sites = sites;
        }
    }

    /** Lock-free cache of the parsed allowlist; re-parsed only when the raw config value changes. */
    private static volatile SiteAllowlist siteAllowlist = new SiteAllowlist(null, null);

    /**
     * Bounded negative cache. Records (host, language, slashlessUri) tuples that we have
     * already determined are NOT canonical pages, so a flood of crawler/bot traffic on bogus
     * paths short-circuits before hitting the identifier / vanity-url / url-map lookups.
     *
     * <p>Tuning: 10k entries × 5-minute TTL. We never cache positives — dotCMS already caches
     * identifiers, and a positive cache here would delay editorial page changes from taking
     * effect (e.g. a page is unpublished but still treated as canonical for up to the TTL).
     * The 5-minute negative TTL is the tradeoff for newly-published pages: a crawler that
     * hit /new-page/ before the page existed will see the un-rewritten URL for up to 5 min.</p>
     */
    private static final Cache<String, Boolean> NEGATIVE_CACHE = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(Duration.ofMinutes(5))
            .build();

    @Override
    public String getName() {
        return NAME;
    }

    @Override
    public String[] getFilters() {
        return new String[]{"/*"};
    }

    @Override
    public Result intercept(final HttpServletRequest request,
                            final HttpServletResponse response) throws IOException {

        // 1. Must end with a slash, must not be the bare root.
        final Optional<String> uriOpt =
                Try.of(() -> new URI(request.getRequestURI()).getPath()).toJavaOptional();
        if (!uriOpt.isPresent()) {
            return Result.NEXT;
        }
        final String uri = uriOpt.get();
        if (uri.length() <= 1 || !uri.endsWith("/")) {
            return Result.NEXT;
        }

        // 2. Skip dotCMS internal / admin / API / asset paths up front.
        //    isVanityUrlFiltered() is the same exclusion list used by Vanity URL matching —
        //    /api/*, /dotAdmin/*, /c/*, /dwr/*, /html/*, /dA/*, /contentAsset/*, /servlet/*, etc.
        if (isInternalPath(request, uri)) {
            return Result.NEXT;
        }

        // 3. Resolve host + language for the page-asset lookups below.
        final Host host = WebAPILocator.getHostWebAPI().getCurrentHostNoThrow(request);
        if (host == null) {
            return Result.NEXT;
        }

        // 3a. Per-site targeting. When TRAILING_SLASH_INCLUDE_SITES is set, only act on the listed
        //     sites. The host is already resolved above, so this adds no extra lookup — just a
        //     cached-set membership test. With the property unset, siteIncluded() returns true
        //     immediately and the instance-wide default behavior is preserved.
        if (!siteIncluded(host)) {
            return Result.NEXT;
        }

        final long languageId = resolveLanguageId(request);
        final String slashlessUri = uri.substring(0, uri.length() - 1);
        final String cacheKey = host.getIdentifier() + '|' + languageId + '|' + slashlessUri;

        // 4. Negative cache short-circuit — we have already concluded this URL is not a
        //    canonical page within the cache TTL. Skip the expensive identifier / vanity /
        //    url-map lookups entirely.
        if (Boolean.FALSE.equals(NEGATIVE_CACHE.getIfPresent(cacheKey))) {
            return Result.NEXT;
        }

        // 5. Classify the slashed URI. File assets and vanity-URL targets are *always* left alone
        //    — a trailing slash is their legitimate canonical form. We deliberately do NOT bail on
        //    isPageAsset() here, because dotCMS normalizes trailing slashes during URL-map matching:
        //    both /blog/kids and /blog/kids/ resolve to the same URL-mapped contentlet, which means
        //    isPageAsset would return true for both forms — and our whole job is to canonicalize
        //    those duplicates to the slashless form.
        if (isFileOrVanity(uri, host, languageId)) {
            NEGATIVE_CACHE.put(cacheKey, Boolean.FALSE);
            return Result.NEXT;
        }

        // 6a. Folders are normally left alone (a trailing slash is canonical for a folder). The one
        //     exception: when TRAILING_SLASH_INCLUDE_INDEX_PAGES is enabled and the folder is backed
        //     by an index page. In that case the slashless folder path serves the very same index
        //     page, so canonicalizing /folder/ -> /folder resolves cleanly and cannot loop (the
        //     slashless form does not end in '/', so the interceptor no-ops on the follow-up).
        //     Note: a folder cached FALSE here (flag off) will keep short-circuiting for up to the
        //     negative-cache TTL after the flag is later turned on — it self-heals within 5 minutes.
        if (isFolder(uri, host)) {
            final boolean includeIndexPages =
                    Config.getBooleanProperty(CONFIG_INCLUDE_INDEX_PAGES, false);
            if (!includeIndexPages || !folderHasIndexPage(uri, host, languageId)) {
                NEGATIVE_CACHE.put(cacheKey, Boolean.FALSE);
                return Result.NEXT;
            }
            // Opted in + folder has an index page: fall through and canonicalize to slashlessUri.
        } else if (!isCanonicalPage(slashlessUri, host, languageId)) {
            // 6b. Not a folder/file/vanity — must resolve to an HTMLPAGE or (opt-in) URL-mapped page.
            NEGATIVE_CACHE.put(cacheKey, Boolean.FALSE);
            return Result.NEXT;
        }

        // 7. Apply the configured mode.
        final String mode = Config.getStringProperty(CONFIG_MODE, MODE_REWRITE).trim().toLowerCase();
        if (MODE_REDIRECT.equals(mode)) {
            return doRedirect(request, response, slashlessUri);
        }
        return doRewrite(request, slashlessUri);
    }

    // ---------------------------------------------------------------------
    // Mode handlers
    // ---------------------------------------------------------------------

    private Result doRewrite(final HttpServletRequest request, final String slashlessUri) {
        request.setAttribute(Constants.CMS_FILTER_URI_OVERRIDE, slashlessUri);
        if (Logger.isDebugEnabled(TrailingSlashInterceptor.class)) {
            Logger.debug(this, "Rewriting trailing-slash URI -> " + slashlessUri);
        }
        return Result.NEXT;
    }

    private Result doRedirect(final HttpServletRequest request,
                              final HttpServletResponse response,
                              final String slashlessUri) throws IOException {

        // Method gate: a 301 to a non-GET request causes the client (per RFC 7231 §6.4.2 +
        // legacy browser behavior) to reissue as GET and drop the request body. POSTing to
        // /some-form/ would silently lose the form data. Only redirect safe/idempotent reads.
        // For other methods, fall through to dotCMS's native trailing-slash handling
        // (STRIP_TRAILING_SLASH_FROM_PAGES, default true) which preserves method + body.
        final String method = request.getMethod();
        if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
            if (Logger.isDebugEnabled(TrailingSlashInterceptor.class)) {
                Logger.debug(this, "Skipping trailing-slash redirect for non-GET/HEAD method: " + method);
            }
            return Result.NEXT;
        }

        final int status = Config.getIntProperty(CONFIG_REDIRECT_STATUS, 301);

        final StringBuilder location = new StringBuilder(slashlessUri);
        final String qs = request.getQueryString();
        if (UtilMethods.isSet(qs)) {
            location.append('?').append(qs);
        }

        response.setStatus(status);
        response.setHeader("Location", location.toString());
        // Intentionally NOT setting Cache-Control: a 301 is heuristically cacheable by browsers
        // and CDNs, which is the entire SEO/perf benefit of canonicalization. If a deployment
        // needs to short-circuit caching during a rocky rollout, set it at the CDN layer.
        // Make sure no body content is written by anything downstream.
        response.setContentLength(0);

        if (Logger.isDebugEnabled(TrailingSlashInterceptor.class)) {
            Logger.debug(this, status + " redirecting trailing-slash URI -> " + location);
        }

        // SKIP_NO_CHAIN stops the InterceptorFilter's interceptor loop only — built-in
        // interceptors registered after us (AnalyticsTrack, EventLog, ResponseMetaData, etc.)
        // are skipped. The remainder of the servlet filter chain (VanityURLFilter,
        // VisitorFilter, CMSFilter) still runs, but the response status + Location are
        // already set and ContentLength=0 prevents any downstream body write from taking
        // effect; the response is committed on the way back out.
        return Result.SKIP_NO_CHAIN;
    }

    // ---------------------------------------------------------------------
    // Detection helpers
    // ---------------------------------------------------------------------

    /**
     * Returns true if the given URI is one we should never touch — dotCMS admin, API endpoints,
     * the dA file servlet, edit-mode iframes, etc.
     */
    private boolean isInternalPath(final HttpServletRequest request, final String uri) {
        if (CMSUrlUtil.isDotAdminRequest(request)) {
            return true;
        }
        return CMSUrlUtil.getInstance().isVanityUrlFiltered(uri);
    }

    /**
     * Returns true if the slashed URI resolves to a file asset or vanity URL — resource types where
     * a trailing slash is the legitimate canonical form and which we always leave alone. We
     * deliberately do NOT check {@code isPageAsset()} here: dotCMS normalizes trailing slashes
     * during URL-map matching, so both forms would return true, but our job is precisely to
     * canonicalize that duplicate.
     */
    private boolean isFileOrVanity(final String slashedUri,
                                   final Host host,
                                   final long languageId) {
        return Try.of(() -> {
            final CMSUrlUtil util = CMSUrlUtil.getInstance();
            return util.isFileAsset(slashedUri, host, languageId)
                    || util.isVanityUrl(slashedUri, host, languageId);
        }).onFailure(e -> Logger.warnEveryAndDebug(TrailingSlashInterceptor.class,
                "fileAsset/vanity lookup failed for " + slashedUri, e, 60_000))
          .getOrElse(false);
    }

    /** Returns true if the slashed URI resolves to a folder. */
    private boolean isFolder(final String slashedUri, final Host host) {
        return Try.of(() -> CMSUrlUtil.getInstance().isFolder(slashedUri, host))
                .onFailure(e -> Logger.warnEveryAndDebug(TrailingSlashInterceptor.class,
                        "folder lookup failed for " + slashedUri, e, 60_000))
                .getOrElse(false);
    }

    /**
     * Returns true if the given folder URI is backed by an index page — a page asset located at
     * {@code <folder>/<CMS_INDEX_PAGE>} (the index document name, default {@code "index"}). When
     * this holds, dotCMS also serves that index page at the slashless folder path, so a
     * {@code /folder/ -> /folder} canonicalization resolves to real content and cannot loop.
     *
     * <p>Folders that are not backed by an index page (e.g. asset-listing folders) return false
     * and are left untouched even when {@code TRAILING_SLASH_INCLUDE_INDEX_PAGES} is enabled —
     * there is no canonical page to redirect them to.</p>
     */
    private boolean folderHasIndexPage(final String folderUri,
                                       final Host host,
                                       final long languageId) {
        return Try.of(() -> {
            final String indexPageName =
                    Config.getStringProperty(CONFIG_CMS_INDEX_PAGE, "index");
            final String base = folderUri.endsWith("/") ? folderUri : folderUri + "/";
            return Boolean.TRUE.equals(CMSUrlUtil.getInstance()
                    .resolvePageAssetSubtype(base + indexPageName, host, languageId)._1());
        }).onFailure(e -> Logger.warnEveryAndDebug(TrailingSlashInterceptor.class,
                "index-page lookup failed for " + folderUri, e, 60_000))
          .getOrElse(false);
    }

    /**
     * Returns true if the slashless URI resolves to a page-like asset that we want to canonicalize
     * to. Uses {@link CMSUrlUtil#resolvePageAssetSubtype} which returns both the boolean and the
     * subtype in a single call — that lets us distinguish path-based HTML pages from URL-mapped
     * detail pages without running a second URL-map pattern scan ourselves.
     *
     * <p>URL-mapped detail pages are gated on the {@code TRAILING_SLASH_INCLUDE_URL_MAPS} flag
     * (default false). When the flag is off and dotCMS reports the URI is a URL-mapped page,
     * we return false so the slashed form is left alone.</p>
     */
    private boolean isCanonicalPage(final String slashlessUri,
                                    final Host host,
                                    final long languageId) {

        final boolean includeUrlMaps = Config.getBooleanProperty(CONFIG_INCLUDE_URL_MAPS, false);

        return Try.of(() -> {
            final Tuple2<Boolean, IAmSubType> result = CMSUrlUtil.getInstance()
                    .resolvePageAssetSubtype(slashlessUri, host, languageId);
            if (!Boolean.TRUE.equals(result._1())) {
                return false;
            }
            // It's a page. If it's a URL-mapped detail page and the operator hasn't opted in,
            // exclude it.
            if (IAmSubType.PAGE_URL_MAP == result._2() && !includeUrlMaps) {
                return false;
            }
            return true;
        }).onFailure(e -> Logger.warnEveryAndDebug(TrailingSlashInterceptor.class,
                "resolvePageAssetSubtype failed for " + slashlessUri, e, 60_000))
          .getOrElse(false);
    }

    /**
     * Returns true if the plugin should act on the given site. When {@link #CONFIG_INCLUDE_SITES}
     * is empty/unset the plugin acts on every site (default). Otherwise only sites whose hostname
     * appears in the allowlist (case-insensitive) are acted on.
     *
     * <p>The allowlist is keyed on the site's canonical hostname ({@link Host#getHostname()}),
     * which dotCMS has already resolved from whatever alias the visitor requested — so a single
     * entry covers all aliases of that site.</p>
     *
     * <p>The parsed set is cached and only rebuilt when the raw config string changes, so the
     * per-request cost is a config-map read plus an O(1) set lookup — no CSV splitting on the
     * hot path.</p>
     */
    private boolean siteIncluded(final Host host) {
        final String raw = Config.getStringProperty(CONFIG_INCLUDE_SITES, "");
        final Set<String> sites = parsedSites(raw);
        if (sites == null) {
            return true; // no allowlist configured — act on all sites
        }
        final String hostname = host.getHostname();
        return hostname != null && sites.contains(hostname.toLowerCase());
    }

    /**
     * Returns the cached, lowercased allowlist parsed from {@code raw}, rebuilding it only when
     * {@code raw} differs from the last-seen value. Returns {@code null} when the list is
     * empty/blank (meaning "act on all sites").
     */
    private static Set<String> parsedSites(final String raw) {
        final SiteAllowlist cached = siteAllowlist;
        // Reference/relaxed-value check: identical raw config -> reuse the parsed set.
        if (cached.raw != null && cached.raw.equals(raw)) {
            return cached.sites;
        }
        Set<String> parsed = null;
        if (UtilMethods.isSet(raw)) {
            final Set<String> names = Arrays.stream(raw.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .map(String::toLowerCase)
                    .collect(Collectors.toCollection(HashSet::new));
            if (!names.isEmpty()) {
                parsed = Collections.unmodifiableSet(names);
            }
        }
        siteAllowlist = new SiteAllowlist(raw, parsed);
        return parsed;
    }

    private long resolveLanguageId(final HttpServletRequest request) {
        // Best-effort: per-request language if the chain has already resolved one, otherwise
        // fall back to the default language. We never want this lookup to throw.
        return Try.of(() -> {
            final Language lang = WebAPILocator.getLanguageWebAPI().getLanguage(request);
            return lang != null ? lang.getId() : APILocator.getLanguageAPI().getDefaultLanguage().getId();
        }).onFailure(e -> Logger.warnEveryAndDebug(TrailingSlashInterceptor.class,
                "language resolution failed; falling back to default", e, 60_000))
          .getOrElse(() -> APILocator.getLanguageAPI().getDefaultLanguage().getId());
    }
}
