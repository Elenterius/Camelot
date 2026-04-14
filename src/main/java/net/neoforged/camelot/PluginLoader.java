package net.neoforged.camelot;

import com.google.common.collect.Multimap;
import com.google.common.collect.MultimapBuilder;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.stream.Stream;

/// Discovers and injects external module providers (plugins) into the bots ServiceLoader
///
/// Each plugin JAR must declare their module providers
/// via the `META-INF/services/net.neoforged.camelot.ModuleProvider` service descriptor.
public final class PluginLoader {

    private static final Logger LOGGER = LoggerFactory.getLogger(PluginLoader.class);
    private static final String SERVICE_DESCRIPTOR = "META-INF/services/" + ModuleProvider.class.getName();

    private PluginLoader() {
    }

    /// This method must be called before the `ServiceLoader.load(ModuleProvider.class)` call in [BotMain].
    ///
    /// Discovers plugins and replaces the thread-context classloader with a composite [URLClassLoader] that
    /// supplies the external module providers and delegates to the original classloader for the internal modules.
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

        if (discoveredPlugins.isEmpty()) return;

        ClassLoader parent = Thread.currentThread().getContextClassLoader();
        URLClassLoader pluginClassLoader = new URLClassLoader(discoveredPlugins.toArray(URL[]::new), parent);
        Thread.currentThread().setContextClassLoader(pluginClassLoader);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                pluginClassLoader.close();
            } catch (IOException e) {
                LOGGER.warn("Failed to close plugin classloader cleanly.", e);
            }
        }, "PluginLoader-ShutdownHook"));
    }

    /// Scans plugins directory for plugin JARs that contain modules
    ///
    /// @return The URLs of the found plugins
    private static List<URL> scanDirectory(Path dir) {
        List<URL> loadablePlugins = new ArrayList<>();

        HashSet<PluginInfo> availablePlugins = new HashSet<>();
        Multimap<String, PluginInfo> moduleOwners = MultimapBuilder.ListMultimapBuilder.hashKeys().arrayListValues().build();

        try (Stream<Path> entries = Files.list(dir)) {
            entries
                    .filter(p -> p.toString().endsWith(".jar"))
                    .sorted()
                    .map(PluginLoader::parsePluginInfo)
                    .filter(Objects::nonNull)
                    .forEach(pluginInfo -> {
                        availablePlugins.add(pluginInfo);
                        for (String className : pluginInfo.moduleCNames) {
                            moduleOwners.put(className, pluginInfo);
                        }
                    });
        } catch (IOException e) {
            LOGGER.error("Failed to scan plugins directory '{}'", dir, e);
            return List.of();
        }

        final int foundPluginsCount = availablePlugins.size();

        for (String moduleClassName : moduleOwners.keySet()) {
            Collection<PluginInfo> pluginsWithSameModule = moduleOwners.get(moduleClassName);
            if (pluginsWithSameModule.size() > 1) {
                for (PluginInfo pluginInfo : pluginsWithSameModule) {
                    String[] duplicates = pluginsWithSameModule.stream().filter(pi -> pi != pluginInfo).map(PluginInfo::getFileName).toArray(String[]::new);
                    LOGGER.warn("Rejected plugin '{}': module provider class '{}' is already declared by {}.", pluginInfo.getFileName(), moduleClassName, duplicates);
                    availablePlugins.remove(pluginInfo);
                }
                pluginsWithSameModule.clear();
            }
        }

        for (PluginInfo pluginInfo : availablePlugins) {
            try {
                URL url = pluginInfo.path.toAbsolutePath().toUri().toURL();
                loadablePlugins.add(url);
                LOGGER.info("Discovered plugin '{}' v{} by vendor ’{}’ which provides {} camelot module(s).", pluginInfo.title, pluginInfo.version, pluginInfo.vendor, pluginInfo.moduleCNames.size());
            } catch (Exception e) {
                LOGGER.warn("Could not convert plugin path to URL: {}", pluginInfo, e);
            }
        }

        int validPluginsCount = loadablePlugins.size();

        LOGGER.info("Discovered {} valid plugin(s) and rejected {} plugin(s)", validPluginsCount, foundPluginsCount - validPluginsCount);

        return loadablePlugins;
    }

    @Nullable
    private static PluginInfo parsePluginInfo(Path path) {
        try (JarFile jar = new JarFile(path.toFile())) {
            JarEntry serviceDescriptor = jar.getJarEntry(SERVICE_DESCRIPTOR);

            if (serviceDescriptor == null) {
                LOGGER.warn("Rejected plugin '{}': missing service descriptor '{}'.", path.getFileName(), SERVICE_DESCRIPTOR);
                return null;
            }

            String serviceContent = new String(jar.getInputStream(serviceDescriptor).readAllBytes()).strip();
            if (serviceContent.isBlank()) {
                LOGGER.warn("Rejected plugin '{}': service descriptor '{}' is empty.", path.getFileName(), SERVICE_DESCRIPTOR);
                return null;
            }

            List<String> declaredModuleProviders = serviceContent.lines()
                    .map(String::strip)
                    .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                    .toList();

            if (declaredModuleProviders.isEmpty()) {
                LOGGER.warn("Rejected plugin '{}': service descriptor '{}' declares no '{}' implementations.", path.getFileName(), SERVICE_DESCRIPTOR, ModuleProvider.class.getSimpleName());
                return null;
            }

            Manifest manifest = jar.getManifest();
            Attributes attrs = manifest != null ? manifest.getMainAttributes() : new Attributes();

            String title = attrs.getOrDefault(Attributes.Name.IMPLEMENTATION_TITLE, path.getFileName().toString()).toString();
            String version = attrs.getOrDefault(Attributes.Name.IMPLEMENTATION_VERSION, "unknown").toString();
            String vendor = attrs.getOrDefault(Attributes.Name.IMPLEMENTATION_VENDOR, "unknown").toString();

            return new PluginInfo(path, title, version, vendor, declaredModuleProviders);

        } catch (IOException e) {
            LOGGER.error("Rejected plugin '{}', failed to parse JAR", path.getFileName(), e);
            return null;
        }
    }

    private record PluginInfo(Path path, String title, String version, String vendor, List<String> moduleCNames) {
        public String getFileName() {
            return path.getFileName().toString();
        }
    }

}
