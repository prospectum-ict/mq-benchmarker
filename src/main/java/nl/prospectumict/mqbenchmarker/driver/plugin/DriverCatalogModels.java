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

import java.util.List;
import java.util.Map;
import java.util.Set;

public final class DriverCatalogModels {

    private DriverCatalogModels() {}

    public record DriverCatalogFile(
            int catalogVersion,
            List<CatalogDriverEntry> drivers
    ) {}

    public record CatalogDriverEntry(
            String id,
            String displayName,
            List<String> brokerTypes,
            String protocol,
            String license,
            boolean builtIn,
            boolean defaultEnabled,
            String installMode,         // "BUILT_IN", "MAVEN_OR_UPLOAD", or "UPLOAD_ONLY"
            String adapterType,         // "JMS_VENDOR" or "NATIVE_DRIVER"
            String adapterClassName,
            String pluginPackagePrefix,
            List<CatalogArtifact> artifacts
    ) {}

    public record CatalogArtifact(
            String groupId,
            String artifactId,
            String version,
            String fileName,
            String sha256
    ) {
        public String mavenRelativePath() {
            return groupId.replace('.', '/') + "/" + artifactId + "/" + version + "/" + fileName;
        }
    }

    /** Persisted in {@code /data/drivers/driver-state.json}. */
    public record PersistedDriverState(
            int schemaVersion,
            boolean setupCompleted,
            Set<String> enabledDriverIds,
            Map<String, List<InstalledArtifactAudit>> installedArtifacts
    ) {}

    public record InstalledArtifactAudit(
            String fileName,
            String sha256,
            long sizeBytes,
            String source,              // "MAVEN_DOWNLOAD" or "MANUAL_UPLOAD"
            String installedAt,
            String installedBy
    ) {}

    /** Driver status DTO exposed to the Web UI and Setup Wizard. */
    public record DriverStatusView(
            String id,
            String displayName,
            List<String> brokerTypes,
            String protocol,
            String license,
            boolean builtIn,
            String installMode,
            boolean installed,
            boolean enabled,
            boolean activeInRuntime,
            List<ArtifactStatusView> artifacts,
            String errorMessage
    ) {}

    public record ArtifactStatusView(
            String fileName,
            String version,
            String expectedSha256,
            boolean presentOnDisk,
            String verifiedSha256
    ) {}
}
