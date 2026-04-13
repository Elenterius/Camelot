package net.neoforged.camelot;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.stream.Stream;

/// Discovers and supplies plugins to the ServiceLoader
///
/// Each plugin JAR must expose its module implementation(s)
/// via the standard `META-INF/services/` ServiceLoader descriptor.
///
/// @implNote [PluginLoader#initialize()] must be called before the `ServiceLoader.load(ModuleProvider.class)` call in [BotMain] .
public final class PluginLoader {

    private static final Logger LOGGER = LoggerFactory.getLogger(PluginLoader.class);
    private static final String SERVICE_DESCRIPTOR = "META-INF/services/" + ModuleProvider.class.getName();

    private PluginLoader() {
    }

    /// Discovers plugins and builds a composite [URLClassLoader] that parents the current context classloader, and
    /// replaces the thread-context classloader so that subsequent [ServiceLoader#load] calls pick up the newly added providers.
    public static void initialize() {
        final Path dir = Path.of("plugins");

        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            LOGGER.error("Failed to create plugins directory.");
            throw new RuntimeException(e);
        }

        LOGGER.info("Scanning for plugins...");

        List<URL> discoveredPlugins = scanDirectory(dir);

        LOGGER.info("Discovered {} plugin(s).", discoveredPlugins.size());

        if (discoveredPlugins.isEmpty()) return;

        ClassLoader parent = Thread.currentThread().getContextClassLoader();
        URLClassLoader pluginClassLoader = new URLClassLoader(discoveredPlugins.toArray(URL[]::new), parent);
        Thread.currentThread().setContextClassLoader(pluginClassLoader);
    }

    /// Scans plugins directory for JARs that contain plugins
    ///
    /// @return The URLs of the found plugin jars
    private static List<URL> scanDirectory(Path dir) {
        List<URL> urls = new ArrayList<>();

        try (Stream<Path> entries = Files.list(dir)) {
            entries
                    .filter(p -> p.toString().endsWith(".jar"))
                    .sorted()
                    .map(PluginLoader::parsePluginInfo)
                    .filter(Objects::nonNull)
                    .forEach(p -> {
                        try {
                            urls.add(p.path.toAbsolutePath().toUri().toURL());
                            LOGGER.info("Discovered plugin '{}' v{} by vendor ’{}’ which provides {} camelot module(s).", p.title, p.version, p.vendor, p.moduleCount);
                        } catch (Exception e) {
                            LOGGER.warn("Could not convert plugin path to URL: {}", p, e);
                        }
                    });
        } catch (IOException e) {
            LOGGER.error("Failed to scan plugins directory '{}'", dir, e);
            return List.of();
        }

        return urls;
    }

    @Nullable
    private static PluginInfo parsePluginInfo(Path path) {
        try (JarFile jar = new JarFile(path.toFile())) {
            JarEntry entry = jar.getJarEntry(SERVICE_DESCRIPTOR);

            if (entry == null) {
                LOGGER.warn("Rejected plugin '{}': missing service descriptor '{}'.", path.getFileName(), SERVICE_DESCRIPTOR);
                return null;
            }

            String content = new String(jar.getInputStream(entry).readAllBytes()).strip();

            if (content.isBlank()) {
                LOGGER.warn("Rejected plugin '{}': service descriptor '{}' is empty.", path.getFileName(), SERVICE_DESCRIPTOR);
                return null;
            }

            int moduleCount = Math.toIntExact(content.lines()
                    .map(String::strip)
                    .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                    .count());

            Manifest manifest = jar.getManifest();
            Attributes attrs = manifest != null ? manifest.getMainAttributes() : new Attributes();

            String title = attrs.getOrDefault(Attributes.Name.IMPLEMENTATION_TITLE, path.getFileName().toString()).toString();
            String version = attrs.getOrDefault(Attributes.Name.IMPLEMENTATION_VERSION, "unknown").toString();
            String vendor = attrs.getOrDefault(Attributes.Name.IMPLEMENTATION_VENDOR, "unknown").toString();

            return new PluginInfo(path, title, version, vendor, moduleCount);

        } catch (IOException e) {
            LOGGER.error("Rejected plugin '{}', failed to parse JAR", path.getFileName(), e);
            return null;
        }
    }

    private record PluginInfo(Path path, String title, String version, String vendor, int moduleCount) {
    }

}
