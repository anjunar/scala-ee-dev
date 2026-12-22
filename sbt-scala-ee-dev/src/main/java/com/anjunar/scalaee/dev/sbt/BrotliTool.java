package com.anjunar.scalaee.dev.sbt;

import com.aayushatharva.brotli4j.Brotli4jLoader;
import com.aayushatharva.brotli4j.encoder.Encoder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.IntStream;

/**
 * Compresses files with Brotli, as small as it goes. {@code sbt bundle} runs it in a JVM of its own, so that sbt's never
 * loads the native library. Its one argument is a file with two lines for each file to compress: its path, and that of
 * the compressed one.
 */
final class BrotliTool {

    private BrotliTool() {}

    public static void main(String[] arguments) throws IOException {
        Brotli4jLoader.ensureAvailability();
        var lines = Files.readAllLines(Path.of(arguments[0]));
        IntStream.range(0, lines.size() / 2).parallel().forEach(i -> {
            try {
                var content = Files.readAllBytes(Path.of(lines.get(2 * i)));
                var parameters = new Encoder.Parameters().setQuality(11).setWindow(24);
                Files.write(Path.of(lines.get(2 * i + 1)), Encoder.compress(content, parameters));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }
}
