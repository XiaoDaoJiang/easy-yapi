package example;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class CaretSyncController {
    private int defaultId = 0;

    @GetMapping("/by-id")
    public int find(int id) {
        return id;
    }

    private int fallback() {
        return defaultId;
    }

    @GetMapping("/by-name")
    public String find(String name) {
        return name;
    }
}
