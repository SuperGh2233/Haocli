package com.haocli.config;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 读取 {@code .env} 文件里的 {@code KEY=VALUE}。
 *
 * <p>只认行首完整匹配 {@code KEY=} 的行，忽略空行和 {@code #} 注释；值两端去空白，
 * 不展开变量、不去引号（需要去引号的调用方自己处理）。默认查找顺序是当前目录的
 * {@code .env}，再是用户主目录的 {@code ~/.env}。
 */
public final class DotEnv {

    public static final String FILE_NAME = ".env";

    private DotEnv() {
    }

    /** 默认查找的文件：当前目录的 .env，然后是 ~/.env。 */
    public static List<Path> defaultFiles() {
        return List.of(Path.of(FILE_NAME), Path.of(System.getProperty("user.home"), FILE_NAME));
    }

    /**
     * 读取一个文件里的值。文件不存在或不是普通文件时返回 null；没有这个 key 返回 null；
     * {@code KEY=} 返回空串。
     *
     * @throws IOException 文件存在但读不出来
     */
    public static String read(Path file, String key) throws IOException {
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        String prefix = key + "=";
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                if (trimmed.startsWith(prefix)) {
                    return trimmed.substring(prefix.length()).trim();
                }
            }
        }
        return null;
    }

    /** 同 {@link #read}，但读不出来时当作没有配置。 */
    public static String readQuietly(Path file, String key) {
        try {
            return read(file, key);
        } catch (IOException e) {
            return null;
        }
    }

    /** 按默认顺序返回第一个写了这个 key 的文件里的值（可能是空串）；都没写返回 null。 */
    public static String lookup(String key) {
        for (Path file : defaultFiles()) {
            String value = readQuietly(file, key);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    /** 按默认顺序返回第一个非空的值；空值会继续看下一个文件。都没有返回 null。 */
    public static String lookupNonBlank(String key) {
        for (Path file : defaultFiles()) {
            String value = readQuietly(file, key);
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }
}
