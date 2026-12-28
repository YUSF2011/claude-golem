package golem;

import com.google.gson.*;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.*;

public class ClaudeGolem implements ModInitializer {
    private static final String MODEL = "claude-sonnet-5-6";
    private static final int MAX_TURNS = 20;
    private static final String GOLEM = "@e[type=minecraft:copper_golem,tag=claude_golem,limit=1]";
    private static final Set<String> ALLOWED = Set.of("setblock", "fill", "clone", "summon", "give",
            "tp", "teleport", "effect", "time", "weather", "particle", "playsound", "say", "tellraw",
            "title", "data", "scoreboard", "tag", "execute", "kill", "enchant", "xp", "experience", "place");
    private final AtomicBoolean busy = new AtomicBoolean();
    private volatile boolean stopped, paused;
    private volatile boolean fly = true;
    private volatile float speed = 5; // commands per second
    private String lastPrompt;
    private int[] pos1, pos2;
    private String areaDim;
    private int groundY;
    private final HttpClient http = HttpClient.newHttpClient();

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registry, env) ->
            dispatcher.register(Commands.literal("claude")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .executes(c -> menu(c.getSource()))
                .then(Commands.literal("prompt").executes(c -> promptScreen(c.getSource())))
                .then(Commands.literal("paste").then(Commands.argument("code", StringArgumentType.greedyString())
                    .executes(c -> paste(c.getSource(), StringArgumentType.getString(c, "code")))))
                .then(Commands.literal("menu").executes(c -> menu(c.getSource())))
                .then(Commands.literal("build").then(Commands.argument("text", StringArgumentType.greedyString())
                    .executes(c -> { start(c.getSource(), StringArgumentType.getString(c, "text")); return 1; })))
                .then(Commands.literal("new").executes(c -> {
                    if (busy.get()) { tell(c.getSource(), "Stop the build first."); return 0; }
                    setCurrent(c.getSource().getServer(), String.valueOf(System.currentTimeMillis()));
                    lastPrompt = null;
                    return promptScreen(c.getSource()); }))
                .then(Commands.literal("chats").executes(c -> chats(c.getSource())))
                .then(Commands.literal("open").then(Commands.argument("id", StringArgumentType.word()).executes(c -> {
                    String id = StringArgumentType.getString(c, "id");
                    if (busy.get() || !id.matches("\\d+")) { tell(c.getSource(), "Stop the build first, or check the chat number."); return 0; }
                    setCurrent(c.getSource().getServer(), id);
                    lastPrompt = null;
                    return promptScreen(c.getSource()); })))
                .then(Commands.literal("delete")
                    .executes(c -> show(c.getSource(), "Delete this chat and its memory?", "",
                        button("Yes, delete it", "claude delete confirm") + "," + button("Keep it", "claude menu")))
                    .then(Commands.literal("confirm").executes(c -> {
                        if (busy.get()) { tell(c.getSource(), "Stop the build first."); return 0; }
                        MinecraftServer server = c.getSource().getServer();
                        try { Files.deleteIfExists(chatFile(server, current(server))); }
                        catch (Exception e) { tell(c.getSource(), "Couldn't delete: " + e.getMessage()); return 0; }
                        setCurrent(server, String.valueOf(System.currentTimeMillis()));
                        lastPrompt = null;
                        tell(c.getSource(), "Chat deleted.");
                        return 1; })))
                .then(Commands.literal("start").executes(c -> {
                    JsonArray past = memory(c.getSource().getServer());
                    if (lastPrompt == null && !past.isEmpty())
                        lastPrompt = past.get(past.size() - 1).getAsJsonObject().get("request").getAsString();
                    if (lastPrompt == null) return promptScreen(c.getSource());
                    start(c.getSource(), lastPrompt); return 1; }))
                .then(Commands.literal("stop").executes(c -> {
                    stopped = true; paused = false; tell(c.getSource(), "Stopping."); return 1; }))
                .then(Commands.literal("pause").executes(c -> {
                    paused = true; tell(c.getSource(), "Paused."); return 1; }))
                .then(Commands.literal("resume").executes(c -> {
                    paused = false; tell(c.getSource(), "Resumed."); return 1; }))
                .then(Commands.literal("pos1").executes(c -> corner(c.getSource(), 1)))
                .then(Commands.literal("pos2").executes(c -> corner(c.getSource(), 2)))
                .then(Commands.literal("clear").executes(c -> {
                    if (busy.get()) { tell(c.getSource(), "Stop the build first."); return 0; }
                    pos1 = pos2 = null; tell(c.getSource(), "Area cleared."); return 1; }))
                .then(Commands.literal("set")
                    .then(Commands.argument("fly", BoolArgumentType.bool())
                    .then(Commands.argument("speed", FloatArgumentType.floatArg(1, 20))
                    .executes(c -> {
                        fly = BoolArgumentType.getBool(c, "fly");
                        speed = FloatArgumentType.getFloat(c, "speed");
                        tell(c.getSource(), "Saved. Flying: " + fly + ", speed: " + speed);
                        return 1; }))))));
    }

    private int corner(CommandSourceStack src, int which) {
        if (busy.get()) { tell(src, "Stop the build first."); return 0; }
        String dim = src.getLevel().dimension().toString();
        if (!dim.equals(areaDim)) { pos1 = pos2 = null; areaDim = dim; }
        Vec3 v = src.getPosition();
        int[] p = {(int) Math.floor(v.x), (int) Math.floor(v.y), (int) Math.floor(v.z)};
        if (which == 1) pos1 = p; else pos2 = p;
        tell(src, "Corner " + which + " set to " + p[0] + " " + p[1] + " " + p[2]);
        return 1;
    }

    private static String button(String label, String command) {
        return "{label:\"" + label + "\",action:{type:\"minecraft:run_command\",command:\"" + command + "\"}}";
    }

    private static String submit(String label, String template) {
        return "{label:\"" + label + "\",action:{type:\"minecraft:dynamic/run_command\",template:\"" + template + "\"}}";
    }

    private int show(CommandSourceStack src, String title, String inputs, String actions) throws CommandSyntaxException {
        String name = src.getPlayerOrException().getScoreboardName();
        String dialog = "{type:\"minecraft:multi_action\",title:\"" + title + "\",inputs:[" + inputs
                + "],actions:[" + actions + "],columns:2,exit_action:{label:\"Close\"}}";
        MinecraftServer server = src.getServer();
        server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "dialog show " + name + " " + dialog);
        return 1;
    }

    private int promptScreen(CommandSourceStack src) throws CommandSyntaxException {
        return show(src, "Paste Commands",
                "{type:\"minecraft:text\",key:\"code\",label:\"Paste the code here\",width:300,max_length:8000}",
                submit("Place It", "claude paste $(code)") + "," + button("Settings", "claude menu"));
    }

    /** Places pasted setblock/fill lines, split by ;; with ~ counted from the lowest corner. No AI needed. */
    private int paste(CommandSourceStack src, String code) {
        ServerLevel level = src.getLevel();
        if (pos1 == null || pos2 == null || !level.dimension().toString().equals(areaDim)) {
            tell(src, "Set both corners in this dimension first.");
            return 0;
        }
        if (!busy.compareAndSet(false, true)) {
            tell(src, "I'm still working on the last request.");
            return 0;
        }
        stopped = false;
        paused = false;
        MinecraftServer server = src.getServer();
        Vec3 pos = src.getPosition();
        int[] base = {Math.min(pos1[0], pos2[0]), Math.min(pos1[1], pos2[1]), Math.min(pos1[2], pos2[2])};
        groundY = base[1];
        // The text box adds a backslash before quotes and backslashes, so take those off.
        String clean = code.replaceAll("\\\\(.)", "$1");
        run(server, level, pos, "kill " + GOLEM);
        run(server, level, pos, "summon minecraft:copper_golem " + base[0] + " " + (base[1] + 1) + " " + base[2]
                + " {NoAI:1b,Invulnerable:1b,PersistenceRequired:1b,Tags:[\"claude_golem\"],"
                + "CustomName:\"Claude\",CustomNameVisible:1b,weather_state:\"oxidized\",next_weather_age:-2L}");
        tell(src, "Placing...");

        Thread.ofVirtual().start(() -> {
            try {
                for (String line : clean.split(";;")) {
                    String text = line.trim().replaceFirst("^/", "");
                    if (text.isEmpty()) continue;
                    if (waitOrStop()) break;
                    server.submit(() -> {
                        if (stopped) return;
                        String cmd = absolute(text, base);
                        if (cmd == null || !inArea(cmd)) {
                            tell(src, "Skipped (not setblock/fill inside the area): " + text);
                            return;
                        }
                        moveGolem(server, level, pos, cmd);
                        String result = execute(server, level, pos, cmd);
                        if (!result.equals("ok")) tell(src, result);
                    }).get();
                    Thread.sleep((long) (1000 / speed));
                }
                server.execute(() -> tell(src, "Done."));
            } catch (Exception e) {
                server.execute(() -> tell(src, "Error: " + e.getMessage()));
            } finally {
                busy.set(false);
            }
        });
        return 1;
    }

    /** Turns the ~ coordinates of a setblock or fill into numbers. Returns null for anything else. */
    private static String absolute(String cmd, int[] base) {
        String[] w = cmd.split(" ");
        int count = w[0].equals("setblock") ? 3 : w[0].equals("fill") ? 6 : 0;
        if (count == 0 || w.length <= count) return null;
        try {
            for (int i = 0; i < count; i++) {
                String v = w[i + 1];
                if (v.startsWith("~"))
                    w[i + 1] = String.valueOf(base[i % 3] + (v.length() == 1 ? 0 : Integer.parseInt(v.substring(1))));
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return String.join(" ", w);
    }

    private int menu(CommandSourceStack src) throws CommandSyntaxException {
        String inputs = "{type:\"minecraft:boolean\",key:\"fly\",label:\"Golem can fly\",initial:" + fly + "},"
                + "{type:\"minecraft:number_range\",key:\"speed\",label:\"Build speed\",start:1,end:20,step:1,initial:" + speed + "}";
        return show(src, "Claude Golem", inputs, String.join(",",
                submit("Save Settings", "claude set $(fly) $(speed)"), button("Continue", "claude prompt"), button("New Chat", "claude new"),
                button("My Chats", "claude chats"), button("Delete This Chat", "claude delete"),
                button("Start Again", "claude start"), button("Stop", "claude stop"),
                button("Pause", "claude pause"), button("Resume", "claude resume"),
                button("Set Corner 1", "claude pos1"), button("Set Corner 2", "claude pos2"),
                button("Clear Area", "claude clear")));
    }

    private void start(CommandSourceStack src, String prompt) {
        if (!busy.compareAndSet(false, true)) {
            tell(src, "I'm still working on the last request.");
            return;
        }
        stopped = false;
        paused = false;
        lastPrompt = prompt;
        MinecraftServer server = src.getServer();
        ServerLevel level = src.getLevel();
        Vec3 pos = src.getPosition();
        int x = (int) Math.floor(pos.x), y = (int) Math.floor(pos.y), z = (int) Math.floor(pos.z);

        if ((pos1 == null) != (pos2 == null) || (pos1 != null && !level.dimension().toString().equals(areaDim))) {
            tell(src, "Set both corners in this dimension, or clear the area.");
            busy.set(false);
            return;
        }
        String area = pos1 == null ? "" : "\nBuild ONLY inside the box from " + Arrays.toString(pos1) + " to "
                + Arrays.toString(pos2) + ", using only setblock, fill, summon and say with whole-number coordinates.";
        groundY = pos1 == null ? y : Math.min(pos1[1], pos2[1]);
        run(server, level, pos, "kill " + GOLEM);
        run(server, level, pos, "summon minecraft:copper_golem " + (x + 2) + " " + y + " " + z
                + " {NoAI:1b,Invulnerable:1b,PersistenceRequired:1b,Tags:[\"claude_golem\"],"
                + "CustomName:\"Claude\",CustomNameVisible:1b,weather_state:\"oxidized\",next_weather_age:-2L}");
        tell(src, "On it...");

        Thread.ofVirtual().start(() -> {
            Work work = new Work();
            try {
                JsonArray past = memory(server);
                String history = past.isEmpty() ? "" : "Earlier builds, oldest first (may have changed since): " + past + "\n";
                agent(src, server, level, pos, work, history + "Player is at " + x + " " + y + " " + z
                        + " in " + level.dimension() + ", yaw " + src.getRotation().y + "." + area + "\nRequest: " + prompt);
            } catch (Exception e) {
                server.execute(() -> tell(src, "Error: " + e.getMessage()));
                work.summary = "Ended with an error.";
            } finally {
                remember(server, level, prompt, work);
                busy.set(false);
            }
        });
    }

    private void agent(CommandSourceStack src, MinecraftServer server, ServerLevel level, Vec3 pos,
                       Work work, String request) throws Exception {
        JsonArray messages = new JsonArray();
        messages.add(message("user", new JsonPrimitive(request)));
        JsonArray tools = JsonParser.parseString("""
            [{"name":"run_commands",
              "description":"Run Minecraft Java 26.3 commands in order (no leading slash). Returns each command's output.",
              "input_schema":{"type":"object","properties":{"commands":{"type":"array","items":{"type":"string"}}},"required":["commands"]}},
             {"name":"write_datapack_file",
              "description":"Create or replace one file in a Java 26.3 datapack, then reload. path looks like data/<namespace>/function/<name>.mcfunction (folder names are singular). pack.mcmeta is written for you.",
              "input_schema":{"type":"object","properties":{"pack":{"type":"string"},"path":{"type":"string"},"content":{"type":"string"}},"required":["pack","path","content"]}}]
            """).getAsJsonArray();

        for (int turn = 0; turn < MAX_TURNS; turn++) {
            if (waitOrStop()) return;
            JsonObject body = new JsonObject();
            body.addProperty("model", MODEL);
            body.addProperty("max_tokens", 8000);
            body.addProperty("system", "You are Claude, a copper golem builder in a Minecraft server. "
                    + "Do what the player asks with commands, using absolute coordinates. Build a few blocks away "
                    + "from the player, never on top of them. Do not destroy existing builds. Prefer fill over many "
                    + "setblocks. For command blocks use setblock with block entity data, e.g. "
                    + "command_block{Command:\"say hi\",auto:0b}. Check command errors and fix them. "
                    + "When finished, reply in one or two short sentences.");
            body.add("tools", tools);
            body.add("messages", messages);

            HttpRequest req = HttpRequest.newBuilder(URI.create("https://api.anthropic.com/v1/messages"))
                    .timeout(Duration.ofMinutes(5))
                    .header("x-api-key", apiKey())
                    .header("anthropic-version", "2023-06-01")
                    .header("content-type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) throw new IllegalStateException("API " + res.statusCode() + ": " + res.body());

            JsonObject reply = JsonParser.parseString(res.body()).getAsJsonObject();
            JsonArray content = reply.getAsJsonArray("content");
            messages.add(message("assistant", content));

            if (waitOrStop()) return;
            JsonArray results = new JsonArray();
            for (JsonElement el : content) {
                JsonObject block = el.getAsJsonObject();
                String type = block.get("type").getAsString();
                if (type.equals("text")) {
                    String text = block.get("text").getAsString();
                    work.summary = text;
                    server.execute(() -> tell(src, text));
                } else if (type.equals("tool_use") && block.get("name").getAsString().equals("write_datapack_file")) {
                    if (waitOrStop()) return;
                    JsonObject in = block.getAsJsonObject("input");
                    String result = server.submit(() -> writeDatapack(server, in)).get();
                    work.packs.add(in.get("pack").getAsString() + "/" + in.get("path").getAsString());
                    JsonObject r = new JsonObject();
                    r.addProperty("type", "tool_result");
                    r.addProperty("tool_use_id", block.get("id").getAsString());
                    r.addProperty("content", result);
                    results.add(r);
                } else if (type.equals("tool_use")) {
                    StringBuilder out = new StringBuilder();
                    for (JsonElement c : block.getAsJsonObject("input").getAsJsonArray("commands")) {
                        String cmd = c.getAsString().replaceFirst("^/", "");
                        if (waitOrStop()) return;
                        String result = server.submit(() -> {
                            if (stopped) return "stopped";
                            if (!inArea(cmd)) return "BLOCKED: outside the selected area";
                            moveGolem(server, level, pos, cmd);
                            return run(server, level, pos, cmd);
                        }).get();
                        if (!result.startsWith("BLOCKED") && !result.equals("stopped")) work.track(cmd);
                        out.append(cmd).append(" -> ").append(result).append('\n');
                        Thread.sleep((long) (1000 / speed));
                    }
                    JsonObject r = new JsonObject();
                    r.addProperty("type", "tool_result");
                    r.addProperty("tool_use_id", block.get("id").getAsString());
                    r.addProperty("content", out.length() > 6000 ? out.substring(out.length() - 6000) : out.toString());
                    results.add(r);
                }
            }
            if (results.isEmpty()) return;
            messages.add(message("user", results));
        }
        server.execute(() -> tell(src, "I hit the step limit, so I stopped."));
    }

    /** What one request did: the box it edited and Claude's last message. */
    private static class Work {
        String summary = "Stopped before finishing.";
        int[] min, max;
        final List<String> packs = new ArrayList<>();

        void track(String cmd) {
            Matcher m = Pattern.compile("^(setblock|fill) (-?\\d+) (-?\\d+) (-?\\d+)(?: (-?\\d+) (-?\\d+) (-?\\d+))?").matcher(cmd);
            if (!m.find()) return;
            for (int g = 2; g <= 5; g += 3) {
                if (m.group(g) == null) continue;
                int[] p = {Integer.parseInt(m.group(g)), Integer.parseInt(m.group(g + 1)), Integer.parseInt(m.group(g + 2))};
                if (min == null) { min = p.clone(); max = p.clone(); }
                for (int i = 0; i < 3; i++) {
                    min[i] = Math.min(min[i], p[i]);
                    max[i] = Math.max(max[i], p[i]);
                }
            }
        }
    }

    private static Path chatDir(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve("claude-golem-chats");
    }

    private static Path chatFile(MinecraftServer server, String id) {
        return chatDir(server).resolve(id + ".json");
    }

    private static String current(MinecraftServer server) {
        try {
            Path file = chatDir(server).resolve("current.txt");
            if (Files.exists(file)) return Files.readString(file).trim();
        } catch (Exception e) {
            throw new IllegalStateException("Couldn't read the current chat", e);
        }
        String id = String.valueOf(System.currentTimeMillis());
        setCurrent(server, id);
        return id;
    }

    private static void setCurrent(MinecraftServer server, String id) {
        try {
            Files.createDirectories(chatDir(server));
            Files.writeString(chatDir(server).resolve("current.txt"), id);
        } catch (Exception e) {
            throw new IllegalStateException("Couldn't switch chat", e);
        }
    }

    /** Everything ever said in the current chat. Fails loudly so a bad read never overwrites it. */
    private static JsonArray memory(MinecraftServer server) {
        try {
            Path file = chatFile(server, current(server));
            return Files.exists(file) ? JsonParser.parseString(Files.readString(file)).getAsJsonArray() : new JsonArray();
        } catch (Exception e) {
            throw new IllegalStateException("Couldn't read this chat: " + e.getMessage(), e);
        }
    }

    private static void remember(MinecraftServer server, ServerLevel level, String prompt, Work work) {
        try {
            JsonArray all = memory(server);
            JsonObject entry = new JsonObject();
            entry.addProperty("request", prompt);
            entry.addProperty("result", work.summary);
            entry.addProperty("dimension", level.dimension().toString());
            if (work.min != null) entry.addProperty("box", Arrays.toString(work.min) + " to " + Arrays.toString(work.max));
            if (!work.packs.isEmpty()) entry.addProperty("datapackFiles", work.packs.toString());
            all.add(entry);
            Path file = chatFile(server, current(server)), tmp = chatDir(server).resolve("saving.tmp");
            Files.writeString(tmp, all.toString());
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            System.err.println("Claude Golem: couldn't save chat: " + e);
        }
    }

    private int chats(CommandSourceStack src) throws CommandSyntaxException {
        List<String> buttons = new ArrayList<>();
        try {
            Files.createDirectories(chatDir(src.getServer()));
            try (var files = Files.list(chatDir(src.getServer()))) {
                for (Path f : files.filter(f -> f.toString().endsWith(".json")).sorted(Comparator.reverseOrder()).toList()) {
                    String title = JsonParser.parseString(Files.readString(f)).getAsJsonArray().get(0)
                            .getAsJsonObject().get("request").getAsString().replaceAll("[^A-Za-z0-9 .,!?-]", "");
                    buttons.add(button(title.substring(0, Math.min(30, title.length())),
                            "claude open " + f.getFileName().toString().replace(".json", "")));
                }
            }
        } catch (Exception e) {
            tell(src, "Couldn't list chats: " + e.getMessage());
            return 0;
        }
        if (buttons.isEmpty()) { tell(src, "No saved chats yet."); return 0; }
        return show(src, "My Chats", "", String.join(",", buttons));
    }

    /** Writes one file into a datapack in the world folder, then reloads. */
    private String writeDatapack(MinecraftServer server, JsonObject in) {
        if (pos1 != null) return "BLOCKED: datapacks can act anywhere, so they're off while a build area is set";
        String pack = in.get("pack").getAsString(), path = in.get("path").getAsString();
        if (!pack.matches("[a-z0-9_-]{1,32}") || path.contains("..")
                || !path.matches("data/[a-z0-9_.-]+/[a-z0-9_./-]+\\.(json|mcfunction)")) return "BLOCKED: bad pack name or path";
        try {
            Path root = server.getWorldPath(LevelResource.DATAPACK_DIR).resolve("claude_" + pack);
            Path file = root.resolve(path);
            Files.createDirectories(file.getParent());
            Files.writeString(root.resolve("pack.mcmeta"),
                    "{\"pack\":{\"description\":\"Made by Claude\",\"min_format\":94,\"max_format\":999}}");
            Files.writeString(file, in.get("content").getAsString());
            server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "reload");
            return "Saved claude_" + pack + "/" + path + " and started a reload";
        } catch (Exception e) {
            return "Failed: " + e.getMessage();
        }
    }

    private boolean waitOrStop() throws InterruptedException {
        while (paused && !stopped) Thread.sleep(200);
        return stopped;
    }

    private boolean inArea(String cmd) {
        if (pos1 == null) return true;
        if (cmd.startsWith("say ")) return true;
        String n = "(-?\\d{1,8})", xyz = " " + n + " " + n + " " + n;
        Matcher m = Pattern.compile("^fill" + xyz + xyz + "(?: .*)?$").matcher(cmd);
        if (m.find()) return inside(m, 1) && inside(m, 4);
        m = Pattern.compile("^(?:setblock|summon [a-z_:]+)" + xyz + "(?: .*)?$").matcher(cmd);
        return m.find() && inside(m, 1);
    }

    private boolean inside(Matcher m, int group) {
        for (int i = 0; i < 3; i++) {
            int v = Integer.parseInt(m.group(group + i));
            if (v < Math.min(pos1[i], pos2[i]) || v > Math.max(pos1[i], pos2[i])) return false;
        }
        return true;
    }

    private void moveGolem(MinecraftServer server, ServerLevel level, Vec3 pos, String cmd) {
        Matcher m = Pattern.compile("^(?:setblock|fill) (-?\\d+) (-?\\d+) (-?\\d+)").matcher(cmd);
        if (m.find()) {
            run(server, level, pos, "tp " + GOLEM + " " + m.group(1) + " "
                    + (fly ? Integer.parseInt(m.group(2)) + 1 : groundY) + " " + (Integer.parseInt(m.group(3)) - 1));
        }
    }

    private static boolean allowed(String cmd) {
        List<String> words = List.of(cmd.trim().split("\\s+"));
        for (int i = 0; i < words.size(); i++) {
            if (i == 0 || words.get(i - 1).equals("run")) {
                if (!ALLOWED.contains(words.get(i).replace("minecraft:", ""))) return false;
            }
        }
        return true;
    }

    private String run(MinecraftServer server, ServerLevel level, Vec3 pos, String cmd) {
        if (!allowed(cmd)) return "BLOCKED: command not allowed";
        return execute(server, level, pos, cmd);
    }

    private String execute(MinecraftServer server, ServerLevel level, Vec3 pos, String cmd) {
        List<String> out = new ArrayList<>();
        CommandSource capture = new CommandSource() {
            public void sendSystemMessage(Component c) { out.add(c.getString()); }
            public boolean acceptsSuccess() { return true; }
            public boolean acceptsFailure() { return true; }
            public boolean shouldInformAdmins() { return false; }
        };
        CommandSourceStack stack = server.createCommandSourceStack()
                .withSource(capture).withLevel(level).withPosition(pos);
        server.getCommands().performPrefixedCommand(stack, cmd);
        return out.isEmpty() ? "ok" : String.join(" | ", out);
    }

    private static JsonObject message(String role, JsonElement content) {
        JsonObject o = new JsonObject();
        o.addProperty("role", role);
        o.add("content", content);
        return o;
    }

    private static String apiKey() throws Exception {
        String env = System.getenv("ANTHROPIC_API_KEY");
        if (env != null && !env.isBlank()) return env.trim();
        Path file = FabricLoader.getInstance().getConfigDir().resolve("claude-golem.key");
        if (Files.exists(file)) return Files.readString(file).trim();
        throw new IllegalStateException("No API key. Put it in config/claude-golem.key");
    }

    private static void tell(CommandSourceStack src, String text) {
        src.sendSystemMessage(Component.literal("<Claude> " + text));
    }
}
