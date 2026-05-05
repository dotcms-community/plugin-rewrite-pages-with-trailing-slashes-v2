package com.dotcms.trailingslashes;

import com.dotcms.filters.interceptor.Result;
import com.dotcms.filters.interceptor.WebInterceptor;
import com.dotmarketing.beans.Host;
import com.dotmarketing.business.APILocator;
import com.dotmarketing.business.web.WebAPILocator;
import com.dotmarketing.cms.urlmap.UrlMapContext;
import com.dotmarketing.cms.urlmap.UrlMapContextBuilder;
import com.dotmarketing.filters.CMSFilter;
import com.dotmarketing.filters.CMSUrlUtil;
import com.dotmarketing.filters.Constants;
import com.dotmarketing.portlets.languagesmanager.model.Language;
import com.dotmarketing.util.Config;
import com.dotmarketing.util.Logger;
import com.dotmarketing.util.PageMode;
import com.dotmarketing.util.UtilMethods;
import com.liferay.portal.model.User;
import io.vavr.control.Try;

import java.io.IOException;
import java.net.URI;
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
 *       preserved on the Location header; the response is finalized and the rest of the filter
 *       chain is skipped (so dotCMS's Language filter cannot append <code>?language_id=N</code>).</li>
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

        // 4. Targeted "leave it alone" guards — only bail for resource types where the slashed
        //    form is the *correct* canonical form. Critically, we do NOT bail on isPageAsset()
        //    here, because dotCMS normalizes trailing slashes during URL-map matching: both
        //    /blog/kids and /blog/kids/ resolve to the same URL-mapped contentlet, which means
        //    isPageAsset would return true for both forms — and our whole job is to canonicalize
        //    those duplicates to the slashless form.
        if (isFileOrFolderOrVanity(uri, host, languageId)) {
            return Result.NEXT;
        }

        // 5. Does the slashless URI resolve to a page (HTMLPAGE or URL-mapped)?
        if (!isCanonicalPage(slashlessUri, host, languageId)) {
            return Result.NEXT;
        }

        // 6. Apply the configured mode.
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

        final int status = Config.getIntProperty(CONFIG_REDIRECT_STATUS, 301);

        final StringBuilder location = new StringBuilder(slashlessUri);
        final String qs = request.getQueryString();
        if (UtilMethods.isSet(qs)) {
            location.append('?').append(qs);
        }

        response.setStatus(status);
        response.setHeader("Location", location.toString());
        response.setHeader("Cache-Control", "no-cache");
        // Make sure no body content is written by anything downstream.
        response.setContentLength(0);

        if (Logger.isDebugEnabled(TrailingSlashInterceptor.class)) {
            Logger.debug(this, status + " redirecting trailing-slash URI -> " + location);
        }

        // SKIP_NO_CHAIN: stop both the interceptor chain *and* the rest of the servlet filter
        // chain. This is what prevents dotCMS's Language filter from appending ?language_id=N
        // to our Location header.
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
        if (CMSFilter.IAm.NOTHING_IN_THE_CMS == null) {
            // Defensive — class is always present, this just keeps the import live.
        }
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
        }).getOrElse(false);
    }

    /**
     * Returns true if the slashless URI resolves to a page-like asset that we want to canonicalize
     * to. Two paths:
     *   1. A URL-mapped detail page — opt-in via TRAILING_SLASH_INCLUDE_URL_MAPS. Checked first
     *      because dotCMS's URL-map normalization causes isPageAsset() to also return true for
     *      URL-mapped paths, so we'd accidentally include them via path 2 if we didn't gate here.
     *   2. A path-based HTML page (the v0.2 behavior).
     */
    private boolean isCanonicalPage(final String slashlessUri,
                                    final Host host,
                                    final long languageId) {

        // (1) URL-mapped detail page — gated on opt-in flag.
        if (isUrlMapped(slashlessUri, host, languageId)) {
            return Config.getBooleanProperty(CONFIG_INCLUDE_URL_MAPS, false);
        }

        // (2) Path-based HTML page.
        return Try.of(() ->
                CMSUrlUtil.getInstance().isPageAsset(slashlessUri, host, languageId)
        ).getOrElse(false);
    }

    private boolean isUrlMapped(final String slashlessUri,
                                final Host host,
                                final long languageId) {
        return Try.of(() -> {
            final User systemUser = APILocator.systemUser();
            final UrlMapContext ctx = UrlMapContextBuilder.builder()
                    .setMode(PageMode.LIVE)
                    .setLanguageId(languageId)
                    .setUri(slashlessUri)
                    .setHost(host)
                    .setUser(systemUser)
                    .setGraphQL(false)
                    .build();
            return APILocator.getURLMapAPI().isUrlPattern(ctx);
        }).getOrElse(false);
    }

    private long resolveLanguageId(final HttpServletRequest request) {
        // Best-effort: per-request language if the chain has already resolved one, otherwise
        // fall back to the default language. We never want this lookup to throw.
        return Try.of(() -> {
            final Language lang = WebAPILocator.getLanguageWebAPI().getLanguage(request);
            return lang != null ? lang.getId() : APILocator.getLanguageAPI().getDefaultLanguage().getId();
        }).getOrElse(() -> APILocator.getLanguageAPI().getDefaultLanguage().getId());
    }
}
