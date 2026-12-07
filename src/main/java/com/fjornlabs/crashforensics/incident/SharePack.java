package com.fjornlabs.crashforensics.incident;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Sharing rules and fixes between servers: one JSON file with this server's own analyzer rules (new rules and edited
 * built-in rules), the built-in rules it switched off, its mod rules and its fixes. Fixes go without their history:
 * no incident ids, staff names or players, only the text, whether players are told, and the findings or mods they
 * belong to. Importing checks everything with the same validation as the panel's editors, shows what would change first,
 * and never replaces something that already exists here unless asked to.
 */
public final class SharePack {
    public static final String FORMAT = "crashforensics-share";
    public static final int VERSION = 1, MAX_ITEMS = 500;

    private SharePack() {
    }

    public static JsonObject export(StaffRules rules, ModInventory mods, FixStore fixes, long nowMs) {
        JsonObject o = new JsonObject();
        o.addProperty("format", FORMAT);
        o.addProperty("version", VERSION);
        o.addProperty("exportedAtMs", nowMs);
        JsonObject snap = rules.snapshot();
        JsonArray rs = new JsonArray();
        for (JsonElement e : snap.getAsJsonArray("staff")) {
            JsonObject r = e.getAsJsonObject().deepCopy();
            r.remove("disabled");
            rs.add(r);
        }
        o.add("rules", rs);
        o.add("disabledBuiltins", snap.getAsJsonArray("disabled"));
        o.add("modRules", mods == null ? new JsonArray() : mods.modRulesJson().getAsJsonArray("rules"));
        JsonArray fx = new JsonArray();
        if (fixes != null) for (FixStore.Fix f : fixes.all()) {
            if (f.targets().isEmpty()) continue;   // belongs to one incident of this server only
            JsonObject j = new JsonObject();
            j.addProperty("text", f.text());
            j.addProperty("tellPlayers", f.tellPlayers());
            JsonArray tg = new JsonArray();
            f.targets().forEach(tg::add);
            j.add("targets", tg);
            j.addProperty("worked", f.count());
            fx.add(j);
        }
        o.add("fixes", fx);
        return o;
    }

    /**
     * @param apply   false = only report what would happen
     * @param replace replace rules and mod rules that exist here with a different content
     * @return per section, one row per item: {name, result (new / changed / kept / same / merged / error), message?}, and totals
     */
    public static JsonObject importPack(JsonObject pack, StaffRules rules, ModInventory mods, FixStore fixes, boolean apply, boolean replace, long nowMs) {
        if (pack == null || !pack.has("format") || !FORMAT.equals(pack.get("format").getAsString()))
            throw new Refused("This is not a CrashForensics share file.");
        if (pack.has("version") && pack.get("version").getAsInt() > VERSION)
            throw new Refused("This share file was made by a newer version of CrashForensics.");
        JsonObject out = new JsonObject();
        int[] totals = new int[3];   // to add, to change, errors
        JsonArray rr = new JsonArray();
        for (JsonElement e : list(pack, "rules")) {
            String name = e instanceof JsonObject o && o.has("id") ? text(o.get("id")) : "?";
            try {
                String res = rules.importRule(e.getAsJsonObject(), replace, apply);
                rr.add(row(name, res, null));
                count(totals, res);
            } catch (Refused | IllegalStateException | ClassCastException ex) {
                rr.add(row(name, "error", msg(ex)));
                totals[2]++;
            }
        }
        for (JsonElement e : list(pack, "disabledBuiltins")) {
            String id = text(e);
            if (!StaffRules.builtinIds().contains(id)) {
                rr.add(row(id, "error", "Not a built-in rule of this version."));
                totals[2]++;
                continue;
            }
            boolean off = rules.snapshot().getAsJsonArray("disabled").contains(e);
            if (off) {
                rr.add(row(id + " (switched off)", "same", null));
                continue;
            }
            if (apply) rules.setDisabled(id, true);
            rr.add(row(id + " (switch off)", "new", null));
            totals[0]++;
        }
        out.add("rules", rr);

        JsonArray mr = new JsonArray();
        List<JsonObject> existing = new ArrayList<>();
        if (mods != null) for (JsonElement e : mods.modRulesJson().getAsJsonArray("rules"))
            if (e instanceof JsonObject o) existing.add(o);
        for (JsonElement e : list(pack, "modRules")) {
            if (!(e instanceof JsonObject in) || mods == null) continue;
            String id = in.has("id") ? text(in.get("id")) : "";
            JsonObject same = null;
            for (JsonObject x : existing)
                if (!id.isEmpty() && x.has("id") && x.get("id").getAsString().equals(id)) same = x;
            String res = same == null ? "new" : same.equals(in) ? "same" : replace ? "changed" : "kept";
            try {
                if (apply && (res.equals("new") || res.equals("changed"))) mods.saveModRule(in);
                else if (!apply && (res.equals("new") || res.equals("changed"))) mods.checkModRule(in);
                mr.add(row(id.isEmpty() ? "(unnamed)" : id, res, null));
                count(totals, res);
            } catch (Refused | IllegalStateException | ClassCastException ex) {
                mr.add(row(id.isEmpty() ? "(unnamed)" : id, "error", msg(ex)));
                totals[2]++;
            }
        }
        out.add("modRules", mr);

        JsonArray fr = new JsonArray();
        for (JsonElement e : list(pack, "fixes")) {
            if (!(e instanceof JsonObject in) || fixes == null) continue;
            String t = in.has("text") ? text(in.get("text")) : "";
            String name = t.length() > 70 ? t.substring(0, 70) + "..." : t;
            try {
                List<String> tg = new ArrayList<>();
                if (in.get("targets") instanceof JsonArray a) for (JsonElement x : a) tg.add(text(x));
                String res = fixes.importFix(t, in.has("tellPlayers") && in.get("tellPlayers").getAsBoolean(), tg, nowMs, apply);
                fr.add(row(name, res, null));
                count(totals, res);
            } catch (Refused | IllegalStateException | ClassCastException ex) {
                fr.add(row(name, "error", msg(ex)));
                totals[2]++;
            }
        }
        out.add("fixes", fr);
        out.addProperty("toAdd", totals[0]);
        out.addProperty("toChange", totals[1]);
        out.addProperty("errors", totals[2]);
        out.addProperty("applied", apply);
        return out;
    }

    private static void count(int[] t, String res) {
        if (res.equals("new")) t[0]++;
        else if (res.equals("changed") || res.equals("merged")) t[1]++;
    }

    private static List<JsonElement> list(JsonObject pack, String key) {
        List<JsonElement> out = new ArrayList<>();
        if (pack.get(key) instanceof JsonArray a) for (JsonElement e : a) {
            if (out.size() >= MAX_ITEMS) break;
            out.add(e);
        }
        return out;
    }

    private static String text(JsonElement e) {
        return e != null && e.isJsonPrimitive() ? Text.note(e.getAsString(), 300) : "";
    }

    private static String msg(RuntimeException ex) {
        return ex instanceof Refused ? ex.getMessage() : "Not in the expected format.";
    }

    private static JsonObject row(String name, String result, String message) {
        JsonObject o = new JsonObject();
        o.addProperty("name", name);
        o.addProperty("result", result);
        if (message != null) o.addProperty("message", message);
        return o;
    }
}
