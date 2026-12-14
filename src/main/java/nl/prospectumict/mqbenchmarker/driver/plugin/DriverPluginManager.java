/*
 * Copyright 2026 Prospectum ICT B.V.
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

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import nl.prospectumict.mqbenchmarker.driver.BenchmarkDriver;
import nl.prospectumict.mqbenchmarker.driver.DriverCapabilities;
import nl.prospectumict.mqbenchmarker.driver.OutboundMessageBuffer;
import nl.prospectumict.mqbenchmarker.driver.jms.JakartaJmsBenchmarkDriver;
import nl.prospectumict.mqbenchmarker.driver.jms.JmsVendorAdapter;
import nl.prospectumict.mqbenchmarker.driver.plugin.DriverCatalogModels.ArtifactStatusView;
import nl.prospectumict.mqbenchmarker.driver.plugin.DriverCatalogModels.CatalogArtifact;
import nl.prospectumict.mqbenchmarker.driver.plugin.DriverCatalogModels.CatalogDriverEntry;
import nl.prospectumict.mqbenchmarker.driver.plugin.DriverCatalogModels.DriverCatalogFile;
import nl.prospectumict.mqbenchmarker.driver.plugin.DriverCatalogModels.DriverStatusView;
import nl.prospectumict.mqbenchmarker.driver.plugin.DriverCatalogModels.InstalledArtifactAudit;
import nl.prospectumict.mqbenchmarker.driver.plugin.DriverCatalogModels.PersistedDriverState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

/**
 * Manages optional broker/protocol driver plugins stored under {@code /data/drivers/},
 * enforcing pinned SHA-256 verification and per-driver ClassLoader isolation.
 * Locked by default in v0.7.x while BenchmarkEngine executes built-in drivers directly.
 */
@Service
public class DriverPluginManager {

    private static final Logger log = LoggerFactory.getLogger(DriverPluginManager.class);
    private static final Pattern HEX_SHA256 = Pattern.compile("^[a-f0-9]{64}$");
    private static final long MAX_ARTIFACT_BYTES = 50L * 1024L * 1024L; // 50 MiB

    private record LoadedPluginHandle(
            BenchmarkDriver driver,
            IsolatedDriverClassLoader classLoader
    ) {}

    private final ObjectMapper mapper;
    private final Path driversBaseDir;
    private final Path stateFile;
    private final String mavenBaseUrl;
    private final boolean allowInsecureMirror;
    private final boolean driversLocked;
    private final boolean allowUnpinnedUpload;
    private final HttpClient httpClient;

    private final Map<String, CatalogDriverEntry> catalogById = new LinkedHashMap<>();
    private final Map<String, LoadedPluginHandle> activePlugins = new ConcurrentHashMap<>();
    private final Map<String, String> lastLoadErrors = new ConcurrentHashMap<>();

    private volatile PersistedDriverState state;

    public DriverPluginManager(
            ObjectMapper mapper,
            @Value("${app.config.dir:${CONFIG_DIR:./data}}") String configDir,
            @Value("${app.drivers.maven-base-url:${APP_MAVEN_MIRROR_URL:https://repo1.maven.org/maven2}}") String mavenBaseUrl,
            @Value("${app.drivers.allow-insecure-mirror:${APP_MAVEN_ALLOW_INSECURE:false}}") boolean allowInsecureMirror,
            @Value("${app.drivers.locked:${APP_DRIVERS_LOCKED:true}}") boolean driversLocked,
            @Value("${app.drivers.allow-unpinned-upload:${APP_DRIVERS_ALLOW_UNPINNED_UPLOAD:false}}") boolean allowUnpinnedUpload
    ) {
        this.mapper = mapper;
        this.driversBaseDir = Paths.get(configDir, "drivers").toAbsolutePath().normalize();
        this.stateFile = this.driversBaseDir.resolve("driver-state.json");
        this.mavenBaseUrl = mavenBaseUrl.endsWith("/")
                ? mavenBaseUrl.substring(0, mavenBaseUrl.length() - 1)
                : mavenBaseUrl;
        this.allowInsecureMirror = allowInsecureMirror;
        this.driversLocked = driversLocked;
        this.allowUnpinnedUpload = allowUnpinnedUpload;
        this.httpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(15))
                .build();
    }

    @PostConstruct
    public synchronized void initialize() {
        loadCatalogFromClasspath();
        this.state = loadOrInitState();

        if (!driversLocked) {
            for (CatalogDriverEntry entry : catalogById.values()) {
                if (!entry.builtIn() && state.enabledDriverIds().contains(entry.id())) {
                    if (areAllArtifactsPresentOnDisk(entry)) {
                        tryActivatePlugin(entry);
                    }
                }
            }
        }
    }

    @PreDestroy
    public synchronized void closeAllLoaders() {
        for (String id : new ArrayList<>(activePlugins.keySet())) {
            unloadPlugin(id);
        }
    }

    public synchronized boolean isSetupCompleted() {
        if (driversLocked || areAllCatalogEntriesBuiltIn()) {
            return true;
        }
        return state != null && state.setupCompleted();
    }

    private boolean areAllCatalogEntriesBuiltIn() {
        if (catalogById.isEmpty()) {
            return false;
        }
        for (CatalogDriverEntry entry : catalogById.values()) {
            if (!entry.builtIn()) {
                return false;
            }
        }
        return true;
    }

    public boolean isDriversLocked() {
        return driversLocked;
    }

    public synchronized boolean isDriverEnabled(String driverId) {
        CatalogDriverEntry entry = catalogById.get(driverId);
        if (driversLocked && entry != null) {
            return entry.builtIn();
        }
        if (state == null) {
            return true;
        }
        if (catalogById.isEmpty() && state.enabledDriverIds().isEmpty()) {
            return true;
        }
        return state.enabledDriverIds().contains(driverId);
    }

    public List<BenchmarkDriver> getActivePluginDrivers() {
        if (driversLocked) {
            return List.of();
        }
        List<BenchmarkDriver> list = new ArrayList<>();
        for (Map.Entry<String, LoadedPluginHandle> entry : activePlugins.entrySet()) {
            if (isDriverEnabled(entry.getKey())) {
                list.add(entry.getValue().driver());
            }
        }
        return List.copyOf(list);
    }

    public synchronized List<DriverStatusView> listDriverStatuses() {
        List<DriverStatusView> views = new ArrayList<>();
        for (CatalogDriverEntry entry : catalogById.values()) {
            List<ArtifactStatusView> artViews = new ArrayList<>();
            boolean allPresent = true;

            if (entry.artifacts() != null) {
                for (CatalogArtifact art : entry.artifacts()) {
                    Path jarPath = resolveArtifactPath(entry.id(), art.fileName());
                    boolean exists = Files.isRegularFile(jarPath);
                    if (!exists) {
                        allPresent = false;
                    }
                    String auditedHash = findAuditedHash(entry.id(), art.fileName());
                    artViews.add(new ArtifactStatusView(
                            art.fileName(), art.version(), art.sha256(), exists, auditedHash));
                }
            }

            boolean installed = entry.builtIn() || allPresent;
            boolean enabled = driversLocked
                    ? entry.builtIn()
                    : (state != null && state.enabledDriverIds().contains(entry.id()));
            boolean active = entry.builtIn()
                    ? enabled
                    : (!driversLocked && activePlugins.containsKey(entry.id()) && enabled);

            views.add(new DriverStatusView(
                    entry.id(),
                    entry.displayName(),
                    entry.brokerTypes(),
                    entry.protocol(),
                    entry.license(),
                    entry.builtIn(),
                    entry.installMode(),
                    installed,
                    enabled,
                    active,
                    artViews,
                    lastLoadErrors.get(entry.id())
            ));
        }
        return views;
    }

    public synchronized DriverStatusView downloadAndActivate(String driverId, String actorUsername) throws Exception {
        ensureMutable();
        CatalogDriverEntry entry = requireCatalogEntry(driverId);
        if (entry.builtIn()) {
            return setDriverEnabled(entry.id(), true, true);
        }
        if ("UPLOAD_ONLY".equalsIgnoreCase(entry.installMode())) {
            throw new IllegalArgumentException("Driver '" + entry.id() + "' requires manual JAR upload.");
        }
        if (!allowInsecureMirror && !mavenBaseUrl.toLowerCase(Locale.ROOT).startsWith("https://")) {
            throw new SecurityException("Refusing non-HTTPS Maven mirror URL: " + mavenBaseUrl);
        }

        Path driverDir = resolveSafeDriverDir(entry.id());
        Files.createDirectories(driverDir);

        List<InstalledArtifactAudit> audits = new ArrayList<>();
        for (CatalogArtifact art : entry.artifacts()) {
            requireValidPinnedSha256(art);
            URI downloadUri = URI.create(mavenBaseUrl + "/" + art.mavenRelativePath());
            log.info("Downloading driver artifact {} from {}", art.fileName(), downloadUri);

            HttpRequest req = HttpRequest.newBuilder(downloadUri)
                    .timeout(Duration.ofSeconds(60))
                    .header("User-Agent", "MQ-Benchmarker-DriverManager/0.7")
                    .GET()
                    .build();

            HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = resp.body()) {
                if (resp.statusCode() != 200) {
                    throw new IOException("Download failed for " + art.fileName()
                            + " (HTTP " + resp.statusCode() + ")");
                }
                InstalledArtifactAudit audit = streamVerifyAndStoreJar(
                        entry.id(), art, body, "MAVEN_DOWNLOAD", actorUsername);
                audits.add(audit);
            }
        }

        recordInstalledAudits(entry.id(), audits);
        setDriverEnabledInternal(entry.id(), true, state.setupCompleted());
        tryActivatePlugin(entry);
        return getSingleStatus(entry.id());
    }

    public synchronized DriverStatusView uploadArtifactJar(
            String driverId,
            String fileName,
            InputStream uploadedStream,
            String actorUsername) throws Exception {

        ensureMutable();
        CatalogDriverEntry entry = requireCatalogEntry(driverId);
        if (entry.builtIn()) {
            throw new IllegalArgumentException("Built-in driver does not accept JAR uploads.");
        }

        CatalogArtifact matchingArtifact = null;
        List<String> expectedNames = new ArrayList<>();
        if (entry.artifacts() != null) {
            for (CatalogArtifact artifact : entry.artifacts()) {
                expectedNames.add(artifact.fileName());
                if (artifact.fileName().equals(fileName)) {
                    matchingArtifact = artifact;
                }
            }
        }

        if (matchingArtifact == null) {
            throw new IllegalArgumentException(
                    "Unexpected filename '" + fileName + "' for driver " + entry.id()
                            + ". Expected one of: " + expectedNames);
        }

        if (matchingArtifact.sha256() == null || matchingArtifact.sha256().isBlank()) {
            if (!allowUnpinnedUpload) {
                throw new SecurityException("Unpinned custom JAR uploads are disabled. "
                        + "Set APP_DRIVERS_ALLOW_UNPINNED_UPLOAD=true to allow licensed uploads for " + entry.id());
            }
        } else {
            requireValidPinnedSha256(matchingArtifact);
        }

        Files.createDirectories(resolveSafeDriverDir(entry.id()));
        InstalledArtifactAudit audit = streamVerifyAndStoreJar(
                entry.id(), matchingArtifact, uploadedStream, "MANUAL_UPLOAD", actorUsername);

        upsertSingleAudit(entry.id(), audit);

        if (areAllArtifactsPresentOnDisk(entry)) {
            setDriverEnabledInternal(entry.id(), true, state.setupCompleted());
            tryActivatePlugin(entry);
        }
        return getSingleStatus(entry.id());
    }

    public synchronized DriverStatusView setDriverEnabled(
            String driverId, boolean enabled, boolean markSetupCompleted) {
        ensureMutable();
        CatalogDriverEntry entry = requireCatalogEntry(driverId);

        if (enabled && !entry.builtIn() && !areAllArtifactsPresentOnDisk(entry)) {
            throw new IllegalStateException(
                    "Cannot enable driver '" + entry.id() + "': JAR artifacts are not installed yet.");
        }

        setDriverEnabledInternal(entry.id(), enabled, markSetupCompleted);

        if (!entry.builtIn()) {
            if (enabled) {
                tryActivatePlugin(entry);
            } else {
                unloadPlugin(entry.id());
            }
        }
        return getSingleStatus(entry.id());
    }

    public synchronized void completeInitialSetup(Set<String> enabledBuiltInIds) {
        ensureMutable();
        Set<String> updated = new LinkedHashSet<>(state.enabledDriverIds());
        for (CatalogDriverEntry entry : catalogById.values()) {
            if (entry.builtIn()) {
                if (enabledBuiltInIds.contains(entry.id())) {
                    updated.add(entry.id());
                } else {
                    updated.remove(entry.id());
                }
            }
        }
        this.state = new PersistedDriverState(1, true, updated, state.installedArtifacts());
        persistStateAtomically(this.state);
    }

    public synchronized DriverStatusView uninstallDriver(String driverId) throws IOException {
        ensureMutable();
        CatalogDriverEntry entry = requireCatalogEntry(driverId);
        if (entry.builtIn()) {
            throw new IllegalArgumentException("Built-in drivers cannot be uninstalled (disable them instead).");
        }

        unloadPlugin(entry.id());
        lastLoadErrors.remove(entry.id());
        setDriverEnabledInternal(entry.id(), false, state.setupCompleted());

        Path baseDir = driversBaseDir.toAbsolutePath().normalize();
        Path dir = baseDir.resolve(entry.id()).toAbsolutePath().normalize();
        if (!dir.startsWith(baseDir)) {
            throw new IllegalArgumentException("Invalid driver id path.");
        }
        if (!baseDir.equals(dir.getParent())) {
            throw new IllegalArgumentException("Driver directory must reside directly under base directory.");
        }

        if (Files.exists(dir) && entry.artifacts() != null) {
            for (CatalogArtifact art : entry.artifacts()) {
                Path artifactPath = dir.resolve(art.fileName()).toAbsolutePath().normalize();
                if (!artifactPath.startsWith(dir)) {
                    throw new IllegalArgumentException("Invalid artifact file path.");
                }
                if (!dir.equals(artifactPath.getParent())) {
                    throw new IllegalArgumentException("Artifact must reside directly inside driver directory.");
                }
                Files.deleteIfExists(artifactPath);
            }
            try {
                Files.deleteIfExists(dir);
            } catch (IOException ignored) {
            }
        }

        removeInstalledAudits(entry.id());
        return getSingleStatus(entry.id());
    }

    private InstalledArtifactAudit streamVerifyAndStoreJar(
            String driverId,
            CatalogArtifact artifact,
            InputStream sourceStream,
            String sourceLabel,
            String actor) throws Exception {

        Path targetJar = resolveArtifactPath(driverId, artifact.fileName());
        Path partFile = resolveArtifactPath(driverId, artifact.fileName() + ".part");

        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        long totalBytes = 0L;

        try {
            try (DigestInputStream dis = new DigestInputStream(sourceStream, sha256);
                 OutputStream out = Files.newOutputStream(partFile)) {

                byte[] buf = new byte[16 * 1024];
                int read;
                while ((read = dis.read(buf)) != -1) {
                    totalBytes += read;
                    if (totalBytes > MAX_ARTIFACT_BYTES) {
                        throw new SecurityException("Artifact exceeds 50 MiB limit: " + artifact.fileName());
                    }
                    out.write(buf, 0, read);
                }
            }

            byte[] actualHashBytes = sha256.digest();
            String actualHex = HexFormat.of().formatHex(actualHashBytes);

            if (artifact.sha256() != null && !artifact.sha256().isBlank()) {
                byte[] expectedBytes = HexFormat.of().parseHex(artifact.sha256().toLowerCase(Locale.ROOT));
                if (!MessageDigest.isEqual(actualHashBytes, expectedBytes)) {
                    throw new SecurityException("SHA-256 mismatch for " + artifact.fileName()
                            + "! Expected " + artifact.sha256() + " but got " + actualHex);
                }
            }

            try (JarFile jar = new JarFile(partFile.toFile(), true)) {
                if (jar.size() == 0) {
                    throw new SecurityException("Uploaded JAR file is empty: " + artifact.fileName());
                }
            }

            restrictPermissionsIfPosix(partFile);
            moveAtomically(partFile, targetJar);
            restrictPermissionsIfPosix(targetJar);

            return new InstalledArtifactAudit(
                    artifact.fileName(),
                    actualHex,
                    totalBytes,
                    sourceLabel,
                    Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(),
                    actor != null ? actor : "admin"
            );
        } catch (Exception ex) {
            Files.deleteIfExists(partFile);
            throw ex;
        }
    }

    private void tryActivatePlugin(CatalogDriverEntry entry) {
        unloadPlugin(entry.id());
        lastLoadErrors.remove(entry.id());

        try {
            List<URL> urls = new ArrayList<>();
            if (entry.artifacts() != null) {
                for (CatalogArtifact art : entry.artifacts()) {
                    Path jarPath = resolveArtifactPath(entry.id(), art.fileName());
                    verifyExistingJarBeforeLoad(entry.id(), art, jarPath);
                    urls.add(jarPath.toUri().toURL());
                }
            }

            IsolatedDriverClassLoader loader = new IsolatedDriverClassLoader(
                    urls.toArray(new URL[0]),
                    DriverPluginManager.class.getClassLoader(),
                    entry.pluginPackagePrefix()
            );

            boolean success = false;
            try {
                BenchmarkDriver loadedDriver = instantiateInPluginContext(entry, loader);
                BenchmarkDriver tcclWrapped = new ContextClassLoaderBenchmarkDriver(loadedDriver, loader);
                activePlugins.put(entry.id(), new LoadedPluginHandle(tcclWrapped, loader));
                log.info("Activated plugin driver '{}' ({})", entry.id(), entry.displayName());
                success = true;
            } finally {
                if (!success) {
                    loader.close();
                }
            }
        } catch (Exception e) {
            log.error("Failed to activate driver plugin '{}': {}", entry.id(), e.getMessage());
            lastLoadErrors.put(entry.id(), e.getMessage());
        }
    }

    private void verifyExistingJarBeforeLoad(String driverId, CatalogArtifact art, Path jarPath) throws Exception {
        if (!Files.isRegularFile(jarPath)) {
            throw new IOException("Missing artifact file: " + jarPath.getFileName());
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(jarPath)) {
            byte[] buf = new byte[16 * 1024];
            int r;
            while ((r = in.read(buf)) != -1) {
                digest.update(buf, 0, r);
            }
        }
        byte[] actualBytes = digest.digest();

        String expectedHex = (art.sha256() != null && !art.sha256().isBlank())
                ? art.sha256().toLowerCase(Locale.ROOT)
                : findAuditedHash(driverId, art.fileName());

        if (expectedHex == null || !HEX_SHA256.matcher(expectedHex).matches()) {
            throw new SecurityException("No trusted SHA-256 record found for " + art.fileName());
        }

        if (!MessageDigest.isEqual(actualBytes, HexFormat.of().parseHex(expectedHex))) {
            throw new SecurityException("Integrity check failed on disk for " + art.fileName()
                    + " (file modified outside DriverPluginManager).");
        }
    }

    private BenchmarkDriver instantiateInPluginContext(
            CatalogDriverEntry entry, IsolatedDriverClassLoader loader) throws Exception {
        Thread current = Thread.currentThread();
        ClassLoader prev = current.getContextClassLoader();
        current.setContextClassLoader(loader);
        try {
            Class<?> clazz = Class.forName(entry.adapterClassName(), true, loader);
            Object instance = clazz.getDeclaredConstructor().newInstance();

            if ("JMS_VENDOR".equalsIgnoreCase(entry.adapterType())) {
                if (!(instance instanceof JmsVendorAdapter jmsAdapter)) {
                    throw new IllegalStateException(entry.adapterClassName() + " does not implement JmsVendorAdapter");
                }
                return new JakartaJmsBenchmarkDriver(jmsAdapter);
            }
            if (instance instanceof BenchmarkDriver nativeDriver) {
                return nativeDriver;
            }
            throw new IllegalStateException(entry.adapterClassName() + " does not implement BenchmarkDriver");
        } finally {
            current.setContextClassLoader(prev);
        }
    }

    private void unloadPlugin(String driverId) {
        LoadedPluginHandle existing = activePlugins.remove(driverId);
        if (existing != null) {
            try {
                existing.classLoader().close();
            } catch (IOException e) {
                log.warn("Failed closing ClassLoader for {}: {}", driverId, e.getMessage());
            }
        }
    }

    private void loadCatalogFromClasspath() {
        ClassPathResource resource = new ClassPathResource("driver-catalog.json");
        if (!resource.exists()) {
            log.info("No driver-catalog.json found on classpath; running with built-in drivers only.");
            return;
        }
        try (InputStream in = resource.getInputStream()) {
            DriverCatalogFile file = mapper.readValue(in, DriverCatalogFile.class);
            catalogById.clear();
            if (file != null && file.drivers() != null) {
                for (CatalogDriverEntry d : file.drivers()) {
                    catalogById.put(d.id(), d);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load driver-catalog.json from classpath", e);
        }
    }

    private PersistedDriverState loadOrInitState() {
        if (isNonEmptyFile(stateFile)) {
            try {
                return mapper.readValue(stateFile.toFile(), PersistedDriverState.class);
            } catch (Exception e) {
                log.error("Failed reading {}, falling back to defaults: {}", stateFile, e.getMessage());
            }
        }
        Set<String> defaults = new LinkedHashSet<>();
        for (CatalogDriverEntry entry : catalogById.values()) {
            if (entry.defaultEnabled()) {
                defaults.add(entry.id());
            }
        }
        return new PersistedDriverState(1, false, defaults, Collections.emptyMap());
    }

    private static boolean isNonEmptyFile(Path file) {
        try {
            return Files.isRegularFile(file) && Files.size(file) > 0L;
        } catch (Exception e) {
            return false;
        }
    }

    private void setDriverEnabledInternal(String driverId, boolean enabled, boolean setupCompleted) {
        Set<String> updated = new LinkedHashSet<>(state.enabledDriverIds());
        if (enabled) {
            updated.add(driverId);
        } else {
            updated.remove(driverId);
        }
        this.state = new PersistedDriverState(1, setupCompleted, updated, state.installedArtifacts());
        persistStateAtomically(this.state);
    }

    private void recordInstalledAudits(String driverId, List<InstalledArtifactAudit> audits) {
        Map<String, List<InstalledArtifactAudit>> map = state.installedArtifacts() != null
                ? new LinkedHashMap<>(state.installedArtifacts())
                : new LinkedHashMap<>();
        map.put(driverId, List.copyOf(audits));
        this.state = new PersistedDriverState(1, state.setupCompleted(), state.enabledDriverIds(), map);
        persistStateAtomically(this.state);
    }

    private void upsertSingleAudit(String driverId, InstalledArtifactAudit audit) {
        Map<String, List<InstalledArtifactAudit>> map = state.installedArtifacts() != null
                ? new LinkedHashMap<>(state.installedArtifacts())
                : new LinkedHashMap<>();
        List<InstalledArtifactAudit> list = new ArrayList<>(map.getOrDefault(driverId, List.of()));
        list.removeIf(a -> a.fileName().equals(audit.fileName()));
        list.add(audit);
        map.put(driverId, List.copyOf(list));
        this.state = new PersistedDriverState(1, state.setupCompleted(), state.enabledDriverIds(), map);
        persistStateAtomically(this.state);
    }

    private void removeInstalledAudits(String driverId) {
        if (state.installedArtifacts() == null || !state.installedArtifacts().containsKey(driverId)) {
            return;
        }
        Map<String, List<InstalledArtifactAudit>> map = new LinkedHashMap<>(state.installedArtifacts());
        map.remove(driverId);
        this.state = new PersistedDriverState(1, state.setupCompleted(), state.enabledDriverIds(), map);
        persistStateAtomically(this.state);
    }

    private void persistStateAtomically(PersistedDriverState toSave) {
        try {
            Files.createDirectories(driversBaseDir);
            Path tmp = stateFile.resolveSibling("driver-state.json.tmp");
            mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), toSave);
            restrictPermissionsIfPosix(tmp);
            moveAtomically(tmp, stateFile);
            restrictPermissionsIfPosix(stateFile);
        } catch (Exception e) {
            throw new IllegalStateException("Failed saving driver-state.json", e);
        }
    }

    private Path resolveSafeDriverDir(String driverId) {
        if (driverId == null || driverId.isBlank()
                || driverId.contains("..") || driverId.contains("/") || driverId.contains("\\")) {
            throw new IllegalArgumentException("Invalid driverId: " + driverId);
        }
        Path baseDir = driversBaseDir.toAbsolutePath().normalize();
        Path dir = baseDir.resolve(driverId).toAbsolutePath().normalize();
        if (!dir.startsWith(baseDir)) {
            throw new IllegalArgumentException("Invalid driver id path.");
        }
        if (!baseDir.equals(dir.getParent())) {
            throw new IllegalArgumentException("Driver directory must reside directly under base directory.");
        }
        return dir;
    }

    private Path resolveArtifactPath(String driverId, String fileName) {
        if (fileName == null || fileName.isBlank()
                || fileName.contains("..") || fileName.contains("/") || fileName.contains("\\")) {
            throw new IllegalArgumentException("Invalid artifact filename: " + fileName);
        }
        Path dir = resolveSafeDriverDir(driverId);
        Path artifactPath = dir.resolve(fileName).toAbsolutePath().normalize();
        if (!artifactPath.startsWith(dir)) {
            throw new IllegalArgumentException("Invalid artifact file path.");
        }
        if (!dir.equals(artifactPath.getParent())) {
            throw new IllegalArgumentException("Artifact must reside directly inside driver directory.");
        }
        return artifactPath;
    }

    private boolean areAllArtifactsPresentOnDisk(CatalogDriverEntry entry) {
        if (entry.artifacts() == null || entry.artifacts().isEmpty()) {
            return entry.builtIn();
        }
        for (CatalogArtifact artifact : entry.artifacts()) {
            if (!Files.isRegularFile(resolveArtifactPath(entry.id(), artifact.fileName()))) {
                return false;
            }
        }
        return true;
    }

    private String findAuditedHash(String driverId, String fileName) {
        if (state == null || state.installedArtifacts() == null) {
            return null;
        }
        List<InstalledArtifactAudit> list = state.installedArtifacts().get(driverId);
        if (list == null) {
            return null;
        }
        for (InstalledArtifactAudit audit : list) {
            if (audit.fileName().equals(fileName)) {
                return audit.sha256();
            }
        }
        return null;
    }

    private CatalogDriverEntry requireCatalogEntry(String driverId) {
        CatalogDriverEntry entry = catalogById.get(driverId);
        if (entry == null) {
            throw new IllegalArgumentException("Unknown driverId: " + driverId);
        }
        return entry;
    }

    private DriverStatusView getSingleStatus(String driverId) {
        for (DriverStatusView status : listDriverStatuses()) {
            if (status.id().equals(driverId)) {
                return status;
            }
        }
        throw new NoSuchElementException("Driver status not found for " + driverId);
    }

    private void requireValidPinnedSha256(CatalogArtifact artifact) {
        String h = artifact.sha256() != null ? artifact.sha256().trim().toLowerCase(Locale.ROOT) : "";
        if (!HEX_SHA256.matcher(h).matches()) {
            throw new IllegalStateException("Catalog entry for " + artifact.fileName()
                    + " does not contain a valid 64-char hex SHA-256 checksum.");
        }
    }

    private void ensureMutable() {
        if (driversLocked) {
            throw new SecurityException("Driver management is locked via APP_DRIVERS_LOCKED=true.");
        }
    }

    private static void moveAtomically(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void restrictPermissionsIfPosix(Path file) {
        try {
            if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            }
        } catch (Exception ignored) {
        }
    }

    private record ContextClassLoaderBenchmarkDriver(
            BenchmarkDriver delegate,
            ClassLoader pluginLoader
    ) implements BenchmarkDriver {

        @Override
        public DriverCapabilities capabilities() {
            return delegate.capabilities();
        }

        @Override
        public boolean supports(String brokerType, String protocol) {
            return delegate.supports(brokerType, protocol);
        }

        @Override
        public DriverRuntime openRuntime(DriverConfig config) throws Exception {
            DriverRuntime raw = callWithLoader(() -> delegate.openRuntime(config));
            return new ContextClassLoaderRuntime(raw, pluginLoader);
        }

        private <T> T callWithLoader(ThrowingSupplier<T> action) throws Exception {
            Thread t = Thread.currentThread();
            ClassLoader prev = t.getContextClassLoader();
            t.setContextClassLoader(pluginLoader);
            try {
                return action.get();
            } finally {
                t.setContextClassLoader(prev);
            }
        }
    }

    private record ContextClassLoaderRuntime(
            BenchmarkDriver.DriverRuntime delegate,
            ClassLoader pluginLoader
    ) implements BenchmarkDriver.DriverRuntime {

        @Override
        public void verifyConnectivity() throws Exception {
            runWithLoader(() -> delegate.verifyConnectivity());
        }

        @Override
        public long purgeDestinations(Set<String> destinations, BooleanSupplier keepPurging) throws Exception {
            return callWithLoader(() -> delegate.purgeDestinations(destinations, keepPurging));
        }

        @Override
        public void adjustMaxConnections(int maxConnections) {
            Thread t = Thread.currentThread();
            ClassLoader prev = t.getContextClassLoader();
            t.setContextClassLoader(pluginLoader);
            try {
                delegate.adjustMaxConnections(maxConnections);
            } finally {
                t.setContextClassLoader(prev);
            }
        }

        @Override
        public void scaleConsumers(
                List<String> listenDestinations,
                int totalConsumerThreads,
                int maxConsumerConnections,
                BenchmarkDriver.InboundMessageHandler handler) {
            Thread t = Thread.currentThread();
            ClassLoader prev = t.getContextClassLoader();
            t.setContextClassLoader(pluginLoader);
            try {
                delegate.scaleConsumers(listenDestinations, totalConsumerThreads, maxConsumerConnections, handler);
            } finally {
                t.setContextClassLoader(prev);
            }
        }

        @Override
        public BenchmarkDriver.ProducerWorkerSession openProducerSession(
                String destinationName, String replyToDestinationName) throws Exception {
            BenchmarkDriver.ProducerWorkerSession session = callWithLoader(
                    () -> delegate.openProducerSession(destinationName, replyToDestinationName));
            return new BenchmarkDriver.ProducerWorkerSession() {
                @Override
                public void send(OutboundMessageBuffer buffer) throws Exception {
                    delegateSend(session, buffer);
                }

                @Override
                public void close() {
                    session.close();
                }
            };
        }

        private void delegateSend(BenchmarkDriver.ProducerWorkerSession session, OutboundMessageBuffer buffer)
                throws Exception {
            runWithLoader(() -> session.send(buffer));
        }

        @Override
        public void close() {
            Thread t = Thread.currentThread();
            ClassLoader prev = t.getContextClassLoader();
            t.setContextClassLoader(pluginLoader);
            try {
                delegate.close();
            } finally {
                t.setContextClassLoader(prev);
            }
        }

        private void runWithLoader(ThrowingRunnable action) throws Exception {
            Thread t = Thread.currentThread();
            ClassLoader prev = t.getContextClassLoader();
            t.setContextClassLoader(pluginLoader);
            try {
                action.run();
            } finally {
                t.setContextClassLoader(prev);
            }
        }

        private <T> T callWithLoader(ThrowingSupplier<T> action) throws Exception {
            Thread t = Thread.currentThread();
            ClassLoader prev = t.getContextClassLoader();
            t.setContextClassLoader(pluginLoader);
            try {
                return action.get();
            } finally {
                t.setContextClassLoader(prev);
            }
        }
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T> {
        T get() throws Exception;
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
