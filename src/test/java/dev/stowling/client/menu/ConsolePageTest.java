package dev.stowling.client.menu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import org.junit.jupiter.api.Test;

class ConsolePageTest {
    @Test
    void linksUseTheRunningConsoleAndPackagedPages() {
        var paths = new HashSet<String>();
        for (var page : ConsolePage.values()) {
            var address = page.address(31415);
            assertEquals("http", address.getScheme());
            assertEquals("127.0.0.1", address.getHost());
            assertEquals(31415, address.getPort());
            assertTrue(paths.add(address.getPath()));
            assertNotNull(getClass().getResource("/stowling-web" + address.getPath()));
        }
    }

    @Test
    void shortcutsAndKeyBindingHaveLabelsInBothLanguages() throws IOException {
        for (String language : new String[] {"zh_cn", "en_us"}) {
            String file = "/assets/stowling/lang/" + language + ".json";
            try (var input = getClass().getResourceAsStream(file)) {
                assertNotNull(input);
                var reader = new InputStreamReader(input, StandardCharsets.UTF_8);
                var labels = JsonParser.parseReader(reader).getAsJsonObject();
                assertTrue(labels.has("key.stowling.open_menu"));
                assertTrue(labels.has("key.category.stowling.menu"));
                for (var page : ConsolePage.values()) {
                    assertFalse(labels.get(page.translationKey()).getAsString().isBlank());
                }
            }
        }
    }

    @Test
    void filteringUsesTheDisplayedNameAndAllowsAnEmptySearch() {
        assertTrue(ConsolePage.TASKS.matches("任务管理", " 任务 "));
        assertTrue(ConsolePage.TASKS.matches("Tasks", "tASK"));
        assertTrue(ConsolePage.STORAGE.matches("库存管理", " "));
        assertFalse(ConsolePage.BACKPACK.matches("背包管理", "库存"));
    }
}
