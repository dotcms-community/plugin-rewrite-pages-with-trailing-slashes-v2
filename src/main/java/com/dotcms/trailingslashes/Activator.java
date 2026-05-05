package com.dotcms.trailingslashes;

import com.dotcms.filters.interceptor.FilterWebInterceptorProvider;
import com.dotcms.filters.interceptor.WebInterceptor;
import com.dotcms.filters.interceptor.WebInterceptorDelegate;
import com.dotmarketing.filters.InterceptorFilter;
import com.dotmarketing.osgi.GenericBundleActivator;
import com.dotmarketing.util.Config;
import com.dotmarketing.util.Logger;
import org.osgi.framework.BundleContext;

public class Activator extends GenericBundleActivator {

    private final WebInterceptor[] interceptors = new WebInterceptor[]{
            new TrailingSlashInterceptor()
    };

    @Override
    public void start(final BundleContext context) throws Exception {

        final FilterWebInterceptorProvider provider =
                FilterWebInterceptorProvider.getInstance(Config.CONTEXT);

        final WebInterceptorDelegate delegate = provider.getDelegate(InterceptorFilter.class);

        for (final WebInterceptor interceptor : interceptors) {
            delegate.addFirst(interceptor);
            Logger.info(this, "Registered " + interceptor.getName());
        }
    }

    @Override
    public void stop(final BundleContext context) throws Exception {

        final FilterWebInterceptorProvider provider =
                FilterWebInterceptorProvider.getInstance(Config.CONTEXT);

        final WebInterceptorDelegate delegate = provider.getDelegate(InterceptorFilter.class);

        for (final WebInterceptor interceptor : interceptors) {
            delegate.remove(interceptor.getName(), true);
            Logger.info(this, "Unregistered " + interceptor.getName());
        }
    }
}
