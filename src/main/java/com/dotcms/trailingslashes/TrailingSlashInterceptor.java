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
import java.util.Optional;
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
 * <p>Detection covers two kinds of "page":</p>
 * <ul>
 *   <li><b>Path-based HTML pages</b> — an Identifier exists at the slashless path and resolves to
 *       a contentlet whose {@link com.dotcms.contenttype.model.type.BaseContentType#HTMLPAGE}
 *       base type. (Backward-compatible with v0.2.)</li>
 *   <li><b>URL-mapped detail pages</b> — controlled by the {@code TRAILING_SLASH_INCLUDE_URL_MAPS}
 *       Config property (default: <b>false</b>, opt-in). When enabled, the slashless URI is
 *       checked against the URL Map API; if it matches a URL Map pattern the request is also
 *       canonicalized.</li>
 * </ul>
 *
 * <p>The interceptor is a no-op for the site root, dotCMS internal/admin paths, file assets,
 * folders, vanity-URL targets, and anything that doesn't resolve to a page.</p>
 */
public class TrailingSlashInterceptor implements WebInterceptor {

    /** Config property name controlling mode. Values: {@code rewrite}, {@code redirect}. */
    public static final String CONFIG_MODE = "TRAILING_SLASH_MODE";
    public static final String MODE_REWRITE = "rewrite";
    public static final String MODE_REDIRECT = "redirect";

    /** Config property: when true, also canonicalize slashed URL-mapped detail pages. */
    public static final String CONFIG_INCLUDE_URL_MAPS = "TRAILING_SLASH_INCLUDE_URL_MAPS";

    /** Config property: redirect status code. Defaults to 301 (Moved Permanently). */
    public static final String CONFIG_REDIRECT_STATUS = "TRAILING_SLASH_REDIRECT_STATUS";

    private static final String NAME = "TrailingSlashInterceptor";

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

        final long languageId = resolveLanguageId(request);
        final String slashlessUri = uri.substring(0, uri.length() - 1);
        final String cacheKey = host.getIdentifier() + '|' + languageId + '|' + slashlessUri;

        // 4. Negative cache short-circuit — we have already concluded this URL is not a
        //    canonical page within the cache TTL. Skip the expensive identifier / vanity /
        //    url-map lookups entirely.
        if (Boolean.FALSE.equals(NEGATIVE_CACHE.getIfPresent(cacheKey))) {
            return Result.NEXT;
        }

        // 5. Targeted "leave it alone" guards — only bail for resource types where the slashed
        //    form is the *correct* canonical form. Critically, we do NOT bail on isPageAsset()
        //    here, because dotCMS normalizes trailing slashes during URL-map matching: both
        //    /blog/kids and /blog/kids/ resolve to the same URL-mapped contentlet, which means
        //    isPageAsset would return true for both forms — and our whole job is to canonicalize
        //    those duplicates to the slashless form.
        if (isFileOrFolderOrVanity(uri, host, languageId)) {
            NEGATIVE_CACHE.put(cacheKey, Boolean.FALSE);
            return Result.NEXT;
        }

        // 6. Does the slashless URI resolve to a page (HTMLPAGE or URL-mapped)?
        if (!isCanonicalPage(slashlessUri, host, languageId)) {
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
     * Returns true if the slashed URI resolves to a folder, file asset, or vanity URL — the three
     * resource types where a trailing slash is the legitimate canonical form. We deliberately do
     * NOT check {@code isPageAsset()} here: dotCMS normalizes trailing slashes during URL-map
     * matching, so both forms would return true, but our job is precisely to canonicalize that
     * duplicate.
     */
    private boolean isFileOrFolderOrVanity(final String slashedUri,
                                           final Host host,
                                           final long languageId) {
        return Try.of(() -> {
            final CMSUrlUtil util = CMSUrlUtil.getInstance();
            return util.isFolder(slashedUri, host)
                    || util.isFileAsset(slashedUri, host, languageId)
                    || util.isVanityUrl(slashedUri, host, languageId);
        }).onFailure(e -> Logger.warnEveryAndDebug(TrailingSlashInterceptor.class,
                "folder/fileAsset/vanity lookup failed for " + slashedUri, e, 60_000))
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
