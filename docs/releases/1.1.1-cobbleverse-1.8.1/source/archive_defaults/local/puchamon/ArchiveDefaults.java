package local.puchamon;

import com.google.gson.JsonArray;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/** Seeds client assets from the official archive already verified by the updater. */
public final class ArchiveDefaults implements PreLaunchEntrypoint {
    private static final Set<String> RETIRED_PACKS = Set.of(
            "file/CobbleMotion RP.zip", "file/EeveelutionsReimagined RP.zip", "file/GlitchDex RP.zip",
            "file/LackingMons RP.zip", "file/MysticMons RP.zip", "file/TDmon RP.zip",
            "file/z DO NOT ENABLE z [E19 Minimap Icons - Credits Only].zip");
    private static final Pattern OLD_SHADER = Pattern.compile(
            "(?m)^shaderPack=ComplementaryUnbound_r5\\.9\\.3( \\+ EuphoriaPatches_1\\.10\\.5)?\\.zip(?=\\r?$)");
    private static final Pattern PACK_SELECTION = Pattern.compile(
            "(?m)^(\\uFEFF?)(resourcePacks|incompatibleResourcePacks):([^\\r\\n]*)");
    private static final Pattern OLD_QUEST_SHORTCUT = Pattern.compile(
            "(?m)^(\\uFEFF?key_key\\.ftbquests\\.gui\\.player_prefs:)key\\.keyboard\\.p(?=\\r?$)");

    private record Asset(String hash, String previous, Path target, String entry) {
        boolean required() { return previous.equals("!"); }
        boolean canUpdate(String current) {
            return required() ? !hash.equals(current) : List.of(previous.split(",")).contains(current);
        }
    }

    @Override
    public void onPreLaunch() {
        try {
            install(FabricLoader.getInstance().getGameDir());
        } catch (Exception failure) {
            throw new IllegalStateException("Puchamon no pudo preparar los recursos oficiales de Cobbleverse.", failure);
        }
    }

    public static void main(String[] args) throws Exception {
        install(Path.of(args[0]));
    }

    static void install(Path directory) throws Exception {
        Path game = directory.toRealPath();
        migrateClientSettings(game, "options.txt");
        migrateClientSettings(game, "config/defaultoptions/options.txt");
        migrateClientSettings(game, "config/defaultoptions/keybindings.txt");
        migrateShaderSelection(game);
        try (InputStream spec = ArchiveDefaults.class.getResourceAsStream("/puchamon-archive-defaults.tsv");
             var lines = new BufferedReader(new InputStreamReader(spec, StandardCharsets.UTF_8))) {
            Path archive = checked(game, "puchamon/downloads/" + lines.readLine() + ".mrpack");
            if (!Files.isRegularFile(archive)) {
                // Freesm's normal entry point downloads the archive before Fabric starts.
                // Direct starts from a fully installed instance can omit that cache.
                return;
            }
            List<Asset> pending = new ArrayList<>();
            for (String line; (line = lines.readLine()) != null;) {
                String[] fields = line.split("\t", -1);
                var target = checked(game, fields[2]);
                var asset = new Asset(fields[0], fields[1], target, fields[3]);
                if (!Files.exists(target) || (!fields[1].isEmpty() && asset.canUpdate(hash(target)))) {
                    pending.add(asset);
                }
            }
            if (pending.isEmpty()) return;
            try (var zip = new ZipFile(archive.toFile())) {
                for (Asset asset : pending) {
                    var entry = zip.getEntry(asset.entry());
                    if (entry == null || entry.isDirectory() || entry.getSize() > 512L * 1024 * 1024) {
                        throw new IOException("Recurso oficial ausente: " + asset.entry());
                    }
                    Files.createDirectories(asset.target().getParent());
                    Path staged = Files.createTempFile(asset.target().getParent(), ".puchamon-", ".asset");
                    try {
                        try (var input = zip.getInputStream(entry)) {
                            Files.copy(input, staged, StandardCopyOption.REPLACE_EXISTING);
                        }
                        if (!hash(staged).equals(asset.hash())) {
                            throw new IOException("Recurso oficial con hash incorrecto: " + asset.entry());
                        }
                        if (Files.exists(asset.target())) {
                            String current = hash(asset.target());
                            if (asset.canUpdate(current)) {
                                if (asset.required()) backUpResource(game, asset.target(), current);
                                Files.move(staged, asset.target(), StandardCopyOption.REPLACE_EXISTING);
                            }
                        } else {
                            Files.move(staged, asset.target());
                        }
                    } finally {
                        Files.deleteIfExists(staged);
                    }
                }
            }
        }
    }

    private static void backUpResource(Path game, Path target, String hash) throws Exception {
        var backup = checked(game, "puchamon/backups/cobbleverse-181-assets/"
                + hash + "/" + target.getFileName());
        Files.createDirectories(backup.getParent());
        if (!Files.exists(backup)) Files.copy(target, backup);
        if (!hash.equals(hash(backup))) throw new IOException("No se pudo guardar el recurso anterior.");
    }

    private static void migrateShaderSelection(Path game) throws IOException {
        var options = checked(game, "config/iris.properties");
        if (!Files.isRegularFile(options)) return;
        String original = Files.readString(options);
        // A previous stock shader name is migrated. The active/inactive setting and
        // explicitly chosen shader profiles are kept.
        String migrated = OLD_SHADER.matcher(original).replaceAll("shaderPack=ComplementaryUnbound_r5.10.zip");
        if (!original.equals(migrated)) replaceText(options, migrated);
    }

    private static void migrateClientSettings(Path game, String relative) throws IOException {
        Path options = checked(game, relative);
        if (!Files.isRegularFile(options)) return;
        String original = Files.readString(options);
        String migrated = original.contains("key_key.lumymon.access_pc:key.keyboard.p")
                ? OLD_QUEST_SHORTCUT.matcher(original).replaceAll("$1key.keyboard.unknown")
                : original;
        Matcher lines = PACK_SELECTION.matcher(migrated);
        StringBuilder result = new StringBuilder();
        while (lines.find()) {
            var selection = parsePacks(lines.group(3));
            if (selection == null || !selection.asList().removeIf(pack ->
                    pack instanceof JsonPrimitive id && id.isString() && RETIRED_PACKS.contains(id.getAsString()))) {
                continue;
            }
            if (lines.group(2).equals("resourcePacks")) {
                insertDefault(selection, "musicnotification:vanillabackport", "highlight:highlight_extended");
                if (Files.isRegularFile(checked(game, "resourcepacks/Better Leaves.zip"))) {
                    insertDefault(selection, "file/Better Leaves.zip", "continuity:default");
                }
            }
            lines.appendReplacement(result, Matcher.quoteReplacement(lines.group(1) + lines.group(2) + ":" + selection));
        }
        lines.appendTail(result);
        if (original.contentEquals(result)) return;
        replaceText(options, result.toString());
    }

    private static void replaceText(Path options, String text) throws IOException {
        Path temporary = Files.createTempFile(options.getParent(), ".puchamon-options-", ".tmp");
        try {
            Files.writeString(temporary, text);
            try {
                Files.move(temporary, options, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, options, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void insertDefault(JsonArray selection, String name, String before) {
        var pack = new JsonPrimitive(name);
        var packs = selection.asList();
        if (packs.contains(pack)) return;
        int anchor = packs.indexOf(new JsonPrimitive(before));
        if (anchor >= 0) packs.add(anchor, pack);
    }

    private static JsonArray parsePacks(String value) {
        try {
            var parsed = JsonParser.parseString(value);
            return parsed.isJsonArray() ? parsed.getAsJsonArray() : null;
        } catch (JsonParseException invalid) {
            return null;
        }
    }

    private static Path checked(Path game, String relative) throws IOException {
        Path path = game.resolve(relative).normalize();
        if (!path.startsWith(game) || path.equals(game)) throw new IOException("Ruta inválida");
        for (Path current = path; !current.equals(game); current = current.getParent()) {
            if (Files.exists(current) && !current.toRealPath().startsWith(game)) {
                throw new IOException("Enlace de recursos fuera de la instancia");
            }
        }
        return path;
    }

    private static String hash(Path path) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(path)) {
            byte[] buffer = new byte[65536];
            for (int n; (n = input.read(buffer)) >= 0;) digest.update(buffer, 0, n);
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
