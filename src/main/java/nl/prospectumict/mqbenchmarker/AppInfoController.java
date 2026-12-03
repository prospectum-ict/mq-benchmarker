package nl.prospectumict.mqbenchmarker;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
public class AppInfoController {

    private final String appVersion;

    public AppInfoController(@Value("${app.version:dev}") String configuredVersion) {
        if (configuredVersion == null || configuredVersion.isBlank() || configuredVersion.startsWith("@")) {
            String pkgVersion = getClass().getPackage().getImplementationVersion();
            this.appVersion = (pkgVersion != null) ? pkgVersion : "dev";
        } else {
            this.appVersion = configuredVersion;
        }
    }

    @GetMapping("/api/info")
    public Map<String, String> publicInfo() {
        return Map.of("version", appVersion);
    }

    @GetMapping("/api/me")
    public Map<String, Object> currentUser(Authentication authentication) {
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return Map.of(
                "authenticated", false,
                "username", "anonymous",
                "roles", List.of(),
                "version", appVersion
            );
        }

        List<String> roles = authentication.getAuthorities().stream()
            .map(GrantedAuthority::getAuthority)
            .toList();

        return Map.of(
            "authenticated", true,
            "username", authentication.getName(),
            "roles", roles,
            "version", appVersion
        );
    }
}
