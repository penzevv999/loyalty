package dev.loyalty.platform.customer;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import tools.jackson.databind.ObjectMapper;

@Controller
public class PwaController {

    private final CustomerUiProperties ui;
    private final ObjectMapper json;

    public PwaController(CustomerUiProperties ui, ObjectMapper json) {
        this.ui = ui;
        this.json = json;
    }

    @GetMapping("/manifest.webmanifest")
    public ResponseEntity<String> manifest() {
        Map<String, Object> body = Map.of(
                "name", ui.getPwaName(),
                "short_name", ui.getPwaShortName(),
                "start_url", "/card",
                "scope", "/",
                "display", "standalone",
                "background_color", "#F0EDE6",
                "theme_color", "#272622",
                "icons", List.of(
                        Map.of("src", "/icons/icon-192.png", "sizes", "192x192", "type", "image/png", "purpose", "any"),
                        Map.of("src", "/icons/icon-512.png", "sizes", "512x512", "type", "image/png", "purpose", "any"),
                        Map.of("src", "/icons/icon-maskable-512.png", "sizes", "512x512", "type", "image/png", "purpose", "maskable")));
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/manifest+json"))
                .cacheControl(CacheControl.maxAge(Duration.ofHours(1)).cachePublic())
                .body(json.writeValueAsString(body));
    }

    @GetMapping("/icons/{name}")
    public ResponseEntity<byte[]> icon(@PathVariable String name) {
        byte[] png = PwaIcons.png(name);
        if (png == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).cacheControl(CacheControl.noCache()).body(png);
    }
}
