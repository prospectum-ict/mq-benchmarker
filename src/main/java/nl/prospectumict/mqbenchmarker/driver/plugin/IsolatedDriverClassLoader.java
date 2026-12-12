/*
 * Copyright 2026 Prospectum-ICT B.V.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package nl.prospectumict.mqbenchmarker.driver.plugin;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * Per-driver ClassLoader that isolates third-party broker SDKs from one another while keeping
 * shared APIs (Jakarta JMS, SLF4J, Spring, and MQ Benchmarker SPIs) parent-first.
 */
public final class IsolatedDriverClassLoader extends URLClassLoader {

    private static final List<String> SHARED_PARENT_PREFIXES = List.of(
            "java.",
            "javax.",
            "jakarta.",
            "jdk.",
            "sun.",
            "org.slf4j.",
            "org.springframework.",
            "org.messaginghub."
    );

    private final ClassLoader appParent;
    private final String pluginPackagePrefix;

    public IsolatedDriverClassLoader(URL[] jarUrls, ClassLoader appParent, String pluginPackagePrefix) {
        super(jarUrls, appParent);
        this.appParent = appParent;
        this.pluginPackagePrefix = pluginPackagePrefix;
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> loaded = findLoadedClass(name);
            if (loaded != null) {
                if (resolve) resolveClass(loaded);
                return loaded;
            }

            // 1. Re-home built-in plugin adapter bytecode into this isolated ClassLoader
            if (pluginPackagePrefix != null && name.startsWith(pluginPackagePrefix)) {
                Class<?> rehomed = definePluginAdapterFromParentBytes(name);
                if (resolve) resolveClass(rehomed);
                return rehomed;
            }

            // 2. Always delegate shared APIs and core MQ Benchmarker SPIs to the parent loader
            if (isSharedParentClass(name)) {
                Class<?> shared = appParent.loadClass(name);
                if (resolve) resolveClass(shared);
                return shared;
            }

            // 3. Load vendor JAR classes child-first to avoid Netty/Proton/JSON version clashes
            try {
                Class<?> foundInPlugin = findClass(name);
                if (resolve) resolveClass(foundInPlugin);
                return foundInPlugin;
            } catch (ClassNotFoundException ignored) {
                Class<?> fallback = appParent.loadClass(name);
                if (resolve) resolveClass(fallback);
                return fallback;
            }
        }
    }

    @Override
    public URL getResource(String name) {
        // Prefer plugin JAR resources for ServiceLoader / ActiveMQ FactoryFinder / IBM MQ NLS lookups
        URL local = findResource(name);
        return local != null ? local : appParent.getResource(name);
    }

    @Override
    public Enumeration<URL> getResources(String name) throws IOException {
        List<URL> combined = new ArrayList<>();
        combined.addAll(Collections.list(findResources(name)));
        combined.addAll(Collections.list(appParent.getResources(name)));
        return Collections.enumeration(combined);
    }

    private boolean isSharedParentClass(String name) {
        if (name.startsWith("nl.prospectumict.mqbenchmarker.")) {
            return pluginPackagePrefix == null || !name.startsWith(pluginPackagePrefix);
        }
        for (String prefix : SHARED_PARENT_PREFIXES) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private Class<?> definePluginAdapterFromParentBytes(String className) throws ClassNotFoundException {
        String resourcePath = className.replace('.', '/') + ".class";
        try (InputStream in = appParent.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new ClassNotFoundException("Plugin adapter bytecode not found: " + resourcePath);
            }
            byte[] bytes = in.readAllBytes();
            int lastDot = className.lastIndexOf('.');
            if (lastDot > 0) {
                String pkg = className.substring(0, lastDot);
                if (getDefinedPackage(pkg) == null) {
                    definePackage(pkg, null, null, null, null, null, null, null);
                }
            }
            return defineClass(className, bytes, 0, bytes.length);
        } catch (IOException e) {
            throw new ClassNotFoundException("Failed reading plugin adapter bytecode for " + className, e);
        }
    }
}
