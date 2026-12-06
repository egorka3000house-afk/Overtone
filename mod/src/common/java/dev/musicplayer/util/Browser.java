package dev.musicplayer.util;

/** Открытие ссылок и папок системными средствами, без зависимостей от API Minecraft. */
public final class Browser {
    private Browser() {}

    public static void open(String url) {
        if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) return;
        launch(url, "rundll32", "url.dll,FileProtocolHandler");
    }

    /** Opens the requested page in Chrome when installed; falls back to the system browser. */
    public static void openChrome(String url) {
        if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) return;
        String os = System.getProperty("os.name", "").toLowerCase();
        try {
            if (os.contains("win")) {
                String pf = System.getenv().getOrDefault("PROGRAMFILES", "C:\\Program Files");
                String pf86 = System.getenv().getOrDefault("PROGRAMFILES(X86)", "C:\\Program Files (x86)");
                String local = System.getenv().getOrDefault("LOCALAPPDATA", "");
                java.util.List<java.nio.file.Path> candidates = new java.util.ArrayList<>();
                candidates.add(java.nio.file.Path.of(pf, "Google", "Chrome", "Application", "chrome.exe"));
                candidates.add(java.nio.file.Path.of(pf86, "Google", "Chrome", "Application", "chrome.exe"));
                if (!local.isBlank()) candidates.add(java.nio.file.Path.of(local, "Google", "Chrome", "Application", "chrome.exe"));
                for (java.nio.file.Path path : candidates) {
                    if (java.nio.file.Files.isExecutable(path)) {
                        new ProcessBuilder(path.toString(), url).start();
                        return;
                    }
                }
                new ProcessBuilder("cmd", "/c", "start", "", "chrome", url).start();
                return;
            }
            if (os.contains("mac")) {
                new ProcessBuilder("open", "-a", "Google Chrome", url).start();
                return;
            }
            for (String command : new String[]{"google-chrome", "google-chrome-stable", "chromium", "chromium-browser"}) {
                try {
                    new ProcessBuilder(command, url).start();
                    return;
                } catch (Exception ignored) { }
            }
        } catch (Exception e) {
            dev.musicplayer.MusicPlayerMod.LOGGER.debug("Could not launch Chrome directly", e);
        }
        open(url);
    }

    /** true — проводник запущен. Путь нормализуется: игровая папка часто заканчивается на «\.». */
    public static boolean openFolder(java.nio.file.Path dir) {
        if (dir == null) return false;
        java.nio.file.Path abs = dir.toAbsolutePath().normalize();
        if (!java.nio.file.Files.isDirectory(abs)) return false;
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("win") && launch(abs.toString(), "rundll32", "url.dll,FileProtocolHandler")) return true;
        if (os.contains("win")) return launch(abs.toString(), "explorer");
        return launch(abs.toString());
    }

    private static boolean launch(String target, String... windowsCommand) {
        try {
            String os = System.getProperty("os.name", "").toLowerCase();
            if (os.contains("win") && windowsCommand.length > 0) {
                String[] cmd = java.util.Arrays.copyOf(windowsCommand, windowsCommand.length + 1);
                cmd[cmd.length - 1] = target;
                new ProcessBuilder(cmd).start();
            } else if (os.contains("mac")) new ProcessBuilder("open", target).start();
            else new ProcessBuilder("xdg-open", target).start();
            return true;
        } catch (Exception e) {
            dev.musicplayer.MusicPlayerMod.LOGGER.warn("Could not open {}", target, e);
            return false;
        }
    }
}
