/*
 * Licensed under the Apache License, Version 2.0.
 */
package io.hyte.platform.rest.internal;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

import org.apache.cxf.bus.extension.Extension;
import org.apache.cxf.bus.extension.ExtensionRegistry;
import org.apache.cxf.bus.extension.TextExtensionFragmentParser;
import org.osgi.framework.Bundle;
import org.osgi.framework.BundleContext;
import org.osgi.framework.BundleEvent;
import org.osgi.framework.wiring.BundleWiring;
import org.osgi.util.tracker.BundleTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Registers the CXF bus extensions ({@value #EXTENSIONS}) of every resolved bundle with CXF's
 * {@link ExtensionRegistry}, and removes them when the bundle goes away.
 *
 * <p>CXF 4 has no OSGi support of its own: a bus only sees the extension files its own class
 * loader can read, which in OSGi is just cxf-core. Without this the HTTP transport, the JAX-RS
 * binding and the management extensions of the other CXF bundles are never loaded. Each
 * extension class is loaded through the bundle that declares it.
 */
final class CxfExtensionTracker extends BundleTracker<List<Extension>> {

    static final String EXTENSIONS = "META-INF/cxf/bus-extensions.txt";

    private static final Logger LOG = LoggerFactory.getLogger(CxfExtensionTracker.class);

    CxfExtensionTracker(BundleContext context) {
        super(context, Bundle.RESOLVED | Bundle.STARTING | Bundle.ACTIVE | Bundle.STOPPING, null);
    }

    @Override
    public List<Extension> addingBundle(Bundle bundle, BundleEvent event) {
        URL url = bundle.getEntry(EXTENSIONS);
        if (url == null) {
            return null;
        }
        BundleWiring wiring = bundle.adapt(BundleWiring.class);
        ClassLoader loader = wiring == null ? null : wiring.getClassLoader();
        if (loader == null) {
            return null;
        }
        List<Extension> extensions = new ArrayList<>();
        try (InputStream in = url.openStream()) {
            for (Extension parsed : new TextExtensionFragmentParser(loader).getExtensions(in)) {
                extensions.add(new BundleExtension(bundle, parsed));
            }
        } catch (IOException e) {
            LOG.warn("Cannot read {} of bundle {}", EXTENSIONS, bundle.getSymbolicName(), e);
            return null;
        }
        ExtensionRegistry.addExtensions(extensions);
        LOG.debug("Registered {} CXF bus extension(s) from {}", extensions.size(), bundle.getSymbolicName());
        return extensions;
    }

    @Override
    public void removedBundle(Bundle bundle, BundleEvent event, List<Extension> extensions) {
        ExtensionRegistry.removeExtensions(extensions);
        LOG.debug("Removed {} CXF bus extension(s) of {}", extensions.size(), bundle.getSymbolicName());
    }

    /** A bus extension whose classes are loaded through the bundle that declares it. */
    static final class BundleExtension extends Extension {

        private final Bundle bundle;

        BundleExtension(Bundle bundle, Extension parsed) {
            super(parsed);
            this.bundle = bundle;
        }

        @Override
        protected Class<?> tryClass(String name, ClassLoader cl) {
            try {
                return bundle.loadClass(name);
            } catch (ClassNotFoundException e) {
                return super.tryClass(name, cl);
            }
        }
    }
}
