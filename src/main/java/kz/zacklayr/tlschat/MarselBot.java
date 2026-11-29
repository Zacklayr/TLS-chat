package kz.zacklayr.tlschat;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

/** Shared REST/realtime reply; only real local photos are advertised. */
final class MarselBot {
    static final String NAME = "Марсель 🐾";

    static String reply(Path directory) {
        String text = "Мурр! Сделай паузу на пять минут и попей чай 🍵.";
        try (var files = Files.list(directory)) {
            var photos = files.filter(p -> Files.isRegularFile(p) && !Files.isSymbolicLink(p))
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)
                            .matches(".*\\.(jpg|jpeg|png|webp|gif)"))
                    .sorted().toList();
            if (!photos.isEmpty()) {
                Path photo = photos.get(ThreadLocalRandom.current().nextInt(photos.size()));
                text += "\n[photo:/photos/marsel/" + URLEncoder.encode(photo.getFileName().toString(),
                        StandardCharsets.UTF_8).replace("+", "%20") + "]";
            }
        } catch (IOException ignored) {
            // An installation without cat photos still gets a text reply.
        }
        return text;
    }
}
