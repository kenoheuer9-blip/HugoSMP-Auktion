package am;

import com.google.gson.*;
import com.mojang.brigadier.arguments.*;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.*;
import net.minecraft.util.Identifier;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.*;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.*;

public class AuktionMod implements ClientModInitializer {
    static class Config {
        String name = "";          // leer = aktueller Account
        // Muss zur Zahlungsnachricht des Servers passen!
        String muster = "^.{0,20}?Du hast \\$?(?<betrag>[\\d.,]+[kKmMbB]?)\\$? von (?<spieler>[.*]?\\w{3,16}) (erhalten|bekommen)[.!]?$";
        String schrift = "minecraft:default";
        String titel = "Auktion";
        String titelfarbe = "FFD700", textfarbe = "FFFFFF", hintergrund = "90000000";
        int x = 5, y = 5;
        float groesse = 1.0f;
        boolean schatten = true;
    }

    private final Gson gson = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private final Path dir = FabricLoader.getInstance().getConfigDir();
    private Config cfg = new Config();
    private final Map<String, BigDecimal> gebote = new LinkedHashMap<>();
    private BigDecimal minimum = BigDecimal.ZERO, bestes = BigDecimal.ZERO;
    private String fuehrend;
    private long ende;
    private boolean laeuft;

    @Override
    public void onInitializeClient() {
        load();
        KeyBinding taste = KeyBindingHelper.registerKeyBinding(new KeyBinding(
            "Auktions-Menü öffnen", InputUtil.Type.KEYSYM, 75, KeyBinding.Category.MISC)); // 75 = K
        ClientTickEvents.END_CLIENT_TICK.register(c -> {
            while (taste.wasPressed()) if (c.currentScreen == null) c.setScreen(new Menue());
        });
        ClientReceiveMessageEvents.GAME.register((msg, overlay) -> {
            if (!overlay) zahlung(msg.getString(), false);
        });
        ClientTickEvents.END_CLIENT_TICK.register(c -> {
            if (laeuft && c.player != null && System.currentTimeMillis() >= ende) beenden();
        });
        HudElementRegistry.addLast(Identifier.of("auktionmod", "hud"), (ctx, tick) -> hud(ctx));
        ClientCommandRegistrationCallback.EVENT.register((d, access) -> d.register(literal("am")
            .then(literal("start").then(argument("sekunden", IntegerArgumentType.integer(5, 86400))
                .executes(c -> start(IntegerArgumentType.getInteger(c, "sekunden"), 0))
                .then(argument("minimum", LongArgumentType.longArg(0))
                    .executes(c -> start(IntegerArgumentType.getInteger(c, "sekunden"),
                        LongArgumentType.getLong(c, "minimum"))))))
            .then(literal("stop").executes(c -> { if (laeuft) beenden(); return 1; }))
            .then(literal("abbrechen").executes(c -> {
                laeuft = false; fuehrend = null;
                say("Auktion abgebrochen. Mit /am rueck alle Einzahlungen zurückzahlen."); return 1; }))
            .then(literal("rueck").executes(c -> { rueck(); return 1; }))
            .then(literal("reload").executes(c -> { load(); say("Config geladen."); return 1; }))
            .then(literal("test").then(argument("text", StringArgumentType.greedyString())
                .executes(c -> { zahlung(StringArgumentType.getString(c, "text"), true); return 1; })))
            .then(literal("set").then(argument("option", StringArgumentType.word())
                .then(argument("wert", StringArgumentType.greedyString())
                    .executes(c -> set(StringArgumentType.getString(c, "option"),
                        StringArgumentType.getString(c, "wert"))))))));
    }

    private class Menue extends Screen {
        private final String[] keys = {"titel", "name", "titelfarbe", "textfarbe", "hintergrund", "schrift", "x", "y", "groesse", "schatten"};
        private final String[] labels = {"Titel", "Ingame-Name", "Titelfarbe", "Textfarbe", "Hintergrund", "Schriftart",
            "Position X", "Position Y", "Größe", "Schatten (true/false)"};
        private final TextFieldWidget[] felder = new TextFieldWidget[10];
        private TextFieldWidget zeit, mindest;

        Menue() { super(Text.literal("Auktion")); }

        @Override
        protected void init() {
            JsonObject o = gson.toJsonTree(cfg).getAsJsonObject();
            zeit = feld(0, "60");
            mindest = feld(1, "0");
            for (int i = 0; i < keys.length; i++) felder[i] = feld(i + 2, o.get(keys[i]).getAsString());
            knopfUnten(0, "Speichern", () -> speichern());
            knopfUnten(1, "Starten", () -> {
                try {
                    int sek = Integer.parseInt(zeit.getText().trim());
                    long min = Long.parseLong(mindest.getText().trim());
                    if (sek < 5 || sek > 86400 || min < 0) throw new NumberFormatException();
                    speichern();
                    if (start(sek, min) == 1) close();
                } catch (NumberFormatException e) { say("Zeit (5-86400) oder Mindestgebot ungültig."); }
            });
            knopfUnten(2, "Beenden", () -> { if (laeuft) beenden(); close(); });
        }

        private TextFieldWidget feld(int i, String wert) {
            var f = new TextFieldWidget(textRenderer, width / 2 - 155 + (i % 2) * 160, 32 + (i / 2) * 28, 150, 16, Text.empty());
            f.setMaxLength(100);
            f.setText(wert);
            return addDrawableChild(f);
        }

        private void knopfUnten(int i, String label, Runnable aktion) {
            addDrawableChild(ButtonWidget.builder(Text.literal(label), b -> aktion.run())
                .dimensions(width / 2 - 155 + i * 105, 202, 100, 20).build());
        }

        private void speichern() {
            for (int i = 0; i < keys.length; i++) set(keys[i], felder[i].getText().isBlank() && keys[i].equals("name") ? "-" : felder[i].getText());
        }

        @Override
        public void render(DrawContext ctx, int mx, int my, float delta) {
            super.render(ctx, mx, my, delta);
            for (int i = 0; i < 12; i++)
                ctx.drawTextWithShadow(textRenderer, i == 0 ? "Dauer in Sekunden" : i == 1 ? "Mindestgebot" : labels[i - 2],
                    width / 2 - 155 + (i % 2) * 160, 22 + (i / 2) * 28, 0xFFFFFFFF);
        }

        @Override
        public boolean shouldPause() { return false; }
    }

    private int start(int sekunden, long min) {
        String ich = MinecraftClient.getInstance().getSession().getUsername();
        if (!cfg.name.isBlank() && !cfg.name.equalsIgnoreCase(ich)) {
            say("Eingestellter Name '" + cfg.name + "' passt nicht zu deinem Account '" + ich + "'.");
            return 0;
        }
        if (laeuft) { say("Es läuft schon eine Auktion."); return 0; }
        if (!gebote.isEmpty()) say("Hinweis: Liste der letzten Auktion wird geleert (steht noch in auktion-log.txt).");
        gebote.clear();
        fuehrend = null;
        bestes = BigDecimal.ZERO;
        minimum = BigDecimal.valueOf(min);
        ende = System.currentTimeMillis() + sekunden * 1000L;
        laeuft = true;
        say("Auktion gestartet: " + sekunden + "s. Gebote per /pay " + ich);
        return 1;
    }

    private void zahlung(String text, boolean test) {
        Matcher m;
        BigDecimal betrag;
        try {
            m = Pattern.compile(cfg.muster).matcher(text.replaceAll("§.", "").trim());
            if (!m.matches()) { if (test) say("Muster passt NICHT."); return; }
            betrag = zahl(m.group("betrag"));
        } catch (IllegalArgumentException e) {
            say("Muster oder Betrag fehlerhaft: " + e.getMessage());
            return;
        }
        String wer = m.group("spieler");
        if (test) { say("Erkannt: " + wer + " zahlt " + betrag.toPlainString()); return; }
        if (!laeuft && gebote.isEmpty()) return;
        log(wer + " " + betrag.toPlainString() + (laeuft ? "" : " (nach Ende)"));
        BigDecimal summe = gebote.merge(wer, betrag, BigDecimal::add);
        if (!laeuft || System.currentTimeMillis() >= ende) {
            say("Zahlung nach Auktionsende von " + wer + " - bitte zurückzahlen (/am rueck).");
        } else if (summe.compareTo(minimum) >= 0 && summe.compareTo(bestes) > 0) {
            bestes = summe;
            fuehrend = wer;
            say(wer + " führt mit " + summe.toPlainString());
        }
    }

    static BigDecimal zahl(String s) {
        s = s.toLowerCase();
        long faktor = s.endsWith("k") ? 1_000L : s.endsWith("m") ? 1_000_000L
            : s.endsWith("b") ? 1_000_000_000L : 1;
        if (faktor > 1) s = s.substring(0, s.length() - 1);
        if (s.matches(".*[.,]\\d{1,2}")) {
            int p = Math.max(s.lastIndexOf('.'), s.lastIndexOf(','));
            s = s.substring(0, p).replaceAll("[.,]", "") + "." + s.substring(p + 1);
        } else s = s.replaceAll("[.,]", "");
        return new BigDecimal(s).multiply(BigDecimal.valueOf(faktor));
    }

    private void beenden() {
        laeuft = false;
        if (fuehrend == null) { say("Auktion beendet: kein gültiges Gebot."); return; }
        var p = MinecraftClient.getInstance().player;
        if (p != null) p.playSound(SoundEvents.ENTITY_PLAYER_LEVELUP, 1f, 1f);
        say("Gewinner: " + fuehrend + " mit " + bestes.toPlainString());
        send(knopf("[Zu ihm: /tpa]", "/tpa " + fuehrend, false).append("  ")
            .append(knopf("[Zu mir: /tpahere]", "/tpahere " + fuehrend, false)));
        rueck();
    }

    private void rueck() {
        if (laeuft) { say("Erst nach der Auktion."); return; }
        gebote.forEach((wer, summe) -> {
            if (!wer.equals(fuehrend))
                send(knopf("[Zurück an " + wer + ": " + summe.toPlainString() + "]",
                    "/pay " + wer + " " + summe.toPlainString(), true));
        });
    }

    private MutableText knopf(String label, String befehl, boolean nurVorschlag) {
        ClickEvent aktion = nurVorschlag ? new ClickEvent.SuggestCommand(befehl) : new ClickEvent.RunCommand(befehl);
        return Text.literal(label).styled(s -> s.withColor(0x55FF55)
            .withClickEvent(aktion));
    }

    private void hud(DrawContext ctx) {
        var mc = MinecraftClient.getInstance();
        if (!laeuft || mc.options.hudHidden) return;
        long rest = Math.max(0, (ende - System.currentTimeMillis() + 999) / 1000);
        List<Text> zeilen = List.of(txt(cfg.titel),
            txt("Restzeit: " + rest / 60 + ":" + String.format("%02d", rest % 60)),
            txt(fuehrend == null ? "Noch kein Gebot" : fuehrend + ": " + bestes.toPlainString()));
        int breite = zeilen.stream().mapToInt(mc.textRenderer::getWidth).max().orElse(0);
        var m = ctx.getMatrices();
        m.pushMatrix();
        m.translate((float) cfg.x, (float) cfg.y);
        m.scale(cfg.groesse, cfg.groesse);
        ctx.fill(0, 0, breite + 8, zeilen.size() * 11 + 6, farbe(cfg.hintergrund));
        for (int i = 0; i < zeilen.size(); i++)
            ctx.drawText(mc.textRenderer, zeilen.get(i), 4, 4 + i * 11,
                farbe(i == 0 ? cfg.titelfarbe : cfg.textfarbe), cfg.schatten);
        m.popMatrix();
    }

    private Text txt(String s) {
        Identifier font = Identifier.tryParse(cfg.schrift);
        return font == null ? Text.literal(s) : Text.literal(s).styled(st -> st.withFont(new StyleSpriteSource.Font(font)));
    }

    static int farbe(String hex) {
        try {
            long v = Long.parseLong(hex.replace("#", ""), 16);
            return (int) (hex.replace("#", "").length() <= 6 ? v | 0xFF000000L : v);
        } catch (NumberFormatException e) { return 0xFFFFFFFF; }
    }

    private int set(String option, String wert) {
        JsonObject o = gson.toJsonTree(cfg).getAsJsonObject();
        if (!o.has(option)) { say("Optionen: " + String.join(", ", o.keySet())); return 0; }
        o.addProperty(option, option.equals("name") && wert.equals("-") ? "" : wert);
        try {
            cfg = gson.fromJson(o, Config.class);
            save();
            if (!(MinecraftClient.getInstance().currentScreen instanceof Menue)) say(option + " gespeichert.");
        } catch (JsonParseException | NumberFormatException e) { say("Ungültiger Wert."); }
        return 1;
    }

    private void load() {
        try {
            Path f = dir.resolve("auktion.json");
            if (Files.exists(f)) cfg = gson.fromJson(Files.readString(f), Config.class);
            else save();
        } catch (IOException | JsonParseException e) { e.printStackTrace(); }
    }

    private void save() {
        try { Files.writeString(dir.resolve("auktion.json"), gson.toJson(cfg)); }
        catch (IOException e) { e.printStackTrace(); }
    }

    private void log(String zeile) {
        try {
            Files.writeString(dir.resolve("auktion-log.txt"), LocalDateTime.now() + " " + zeile + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) { e.printStackTrace(); }
    }

    private void say(String s) { send(Text.literal("[Auktion] " + s)); }

    private void send(Text t) {
        var p = MinecraftClient.getInstance().player;
        if (p != null) p.sendMessage(t, false);
    }
}
