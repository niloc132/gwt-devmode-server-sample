package com.vertispan.gwt.devmode.jetty12;

import com.google.gwt.core.ext.ServletContainer;
import com.google.gwt.core.ext.ServletContainerLauncher;
import com.google.gwt.core.ext.TreeLogger;
import com.google.gwt.core.ext.UnableToCompleteException;
import com.google.gwt.thirdparty.guava.common.io.MoreFiles;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Service-loaded automatically - if it is the only item the loader finds, will be the default, else
 * can be specified directly by its name {@code Jetty12.1}.
 */
public class Jetty12Launcher extends ServletContainerLauncher {

    private Path tempDirectory;
    private URL[] classpath;

    @Override
    public String getName() {
        return "Jetty12.1_ee11";
    }

    @Override
    public ServletContainer start(TreeLogger logger, int port, File appRootDir) throws Exception {
        ClassLoader contextClassLoader = Thread.currentThread().getContextClassLoader();
        // Use the platform classloader rather than our current context classloader to avoid exposing any GWT types
        // or classpath elements to the server application. It seems this could be null as well, no impact on the called
        // code from some simple testing.
        ClassLoader parent = URLClassLoader.getPlatformClassLoader();

        URL[] urls = getUrls(contextClassLoader);
        URLClassLoader serverClassLoader = new URLClassLoader(getName() + "-classloader", urls, parent);

        // TODO provide a way to pass the logger into the classloader
        return new ReflectiveContainer(appRootDir.getPath(), port, serverClassLoader);
    }

    /**
     * Read from the classpath list written into the launcher jar at build time, and returns a list of URLs to those jars
     * so that the actual server can be started.
     *
     * @param classLoader the classloader to read the jars from
     * @return an array of URLs to load
     */
    protected URL[] getUrls(ClassLoader classLoader) throws IOException {
        if (classpath != null) {
            return classpath;
        }
        final List<String> jars;
        try (InputStream is = classLoader.getResourceAsStream(getName() + "/list.txt")) {
            if (is == null) {
                throw new IllegalStateException("Can't read " + getName() + "/list.txt from classapath");
            }
            try (BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                jars = r.lines().toList();
            }
        }

        tempDirectory = Files.createTempDirectory(getName());
        // Try to ensure we can delete on exit
        tempDirectory.toFile().deleteOnExit();

        classpath = jars.stream()
                .map(jar -> {
                    // Ideally we load from the jar itself, but it seems we would need a custom classloader impl
                    // for that
                    URL resource = classLoader.getResource(getName() + "/" + jar);
                    if (resource == null) {
                        throw new IllegalStateException("Can't find " + getName() + "/" + jar);
                    }
                    // Instead, copy each item to a temp dir to be deleted when we exit
                    Path out = tempDirectory.resolve(jar);
                    try (InputStream in = resource.openStream()) {
                        Files.copy(in, out);
                        return out.toFile().toURL();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                })
                .toArray(URL[]::new);

        return classpath;
    }


    /**
     * Delegates to a similar interface that runs inside the server classloader.
     */
    private class ReflectiveContainer extends ServletContainer {
        private final ClassLoader serverClassLoader;
        private Object server;
        private int port;

        private ReflectiveContainer(String path, int port, ClassLoader serverClassLoader) {
            this.serverClassLoader = serverClassLoader;

            server(() -> {
                try {
                    Class<?> bootstrapClass = serverClassLoader.loadClass("com.vertispan.gwt.devmode.bootstrap.jetty12.Jetty12Bootstrap");
                    server = bootstrapClass.getDeclaredConstructor(String.class, int.class).newInstance(path, port);
                    this.port = (Integer) server.getClass().getMethod("getPort").invoke(server);
                } catch (ClassNotFoundException | InvocationTargetException | InstantiationException |
                         NoSuchMethodException | IllegalAccessException e) {
                    throw new RuntimeException(e);
                }
            });
        }

        private void server(Runnable r) {
            ClassLoader contextClassLoader = Thread.currentThread().getContextClassLoader();

            try {
                Thread.currentThread().setContextClassLoader(serverClassLoader);
                r.run();
            } finally {
                Thread.currentThread().setContextClassLoader(contextClassLoader);
            }
        }

        @Override
        public int getPort() {
            return port;
        }

        @Override
        public void refresh() throws UnableToCompleteException {
            server(() -> {
                try {
                    server.getClass().getMethod("refresh").invoke(server);
                } catch (IllegalAccessException | InvocationTargetException | NoSuchMethodException e) {
                    //TODO log, then throw UTCEx
                    throw new RuntimeException(e);
                }
            });
        }

        @Override
        public void stop() throws UnableToCompleteException {
            server(() -> {
                try {
                    server.getClass().getMethod("stop").invoke(server);
                } catch (IllegalAccessException | InvocationTargetException | NoSuchMethodException e) {
                    //TODO log, then throw UTCEx
                    throw new RuntimeException(e);
                }
            });
            try {
                MoreFiles.deleteDirectoryContents(tempDirectory);
            } catch (IOException e) {
                // Ignore failure here, we'll get another try on shutdown of the JVM
            }
        }
    }
}
