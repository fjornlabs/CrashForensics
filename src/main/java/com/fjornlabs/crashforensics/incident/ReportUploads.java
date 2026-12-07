package com.fjornlabs.crashforensics.incident;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * What a player's game adds to their bug report (the in-game window): its latest.log, its session info (mods and system)
 * and pictures they chose. Same rules as crash uploads: validated first so nothing is stored if any part is bad, text redacted
 * (IP addresses, home-folder names, tokens), sizes capped. Up to 3 pictures the player chose, PNG or JPEG of at most 3 MB each.
 */
final class ReportUploads {
    private ReportUploads() {
    }

    /**
     * body: {files:[{name,kind,text}], images?: [{name, data (base64)}]}. Returns how many parts were stored.
     */
    static int attach(IncidentStore store, IncidentService service, String id, String name, JsonObject body, long now) {
        record Clean(String name, String kind, String text) {
        }
        List<Clean> clean = new ArrayList<>();
        long total = 0;
        if (body.get("files") instanceof JsonArray files) {
            if (files.size() > 5) throw new Refused("at most 5 files");
            for (JsonElement e : files) {
                if (!(e instanceof JsonObject f)) throw new Refused("bad file entry");
                String kind = str(f, "kind");
                if (!kind.equals("log") && !kind.equals("other")) throw new Refused("bad file kind");
                String text = str(f, "text");
                if (text.isBlank()) continue;
                if (text.length() > ClientUploads.MAX_FILE_CHARS) throw new Refused("a file is too large");
                total += text.length();
                if (total > ClientUploads.MAX_TOTAL_CHARS) throw new Refused("upload is too large");
                clean.add(new Clean(Text.label(str(f, "name"), "file.log"), kind, ClientUploads.redact(text)));
            }
        }
        // pictures the player chose: [{name, data (base64)}], PNG or JPEG, at most 3 of 3 MB each
        List<byte[]> images = new ArrayList<>();
        if (body.get("images") instanceof JsonArray imgs) {
            if (imgs.size() > IncidentStore.MAX_IMAGES)
                throw new Refused("at most " + IncidentStore.MAX_IMAGES + " pictures");
            for (JsonElement e : imgs) {
                String b64 = e instanceof JsonObject io ? str(io, "data") : "";
                if (b64.isEmpty()) continue;
                if (b64.length() > IncidentStore.MAX_IMAGE_BYTES / 3 * 4 + 8)
                    throw new Refused("a picture is larger than 3 MB");
                byte[] d;
                try {
                    d = Base64.getDecoder().decode(b64);
                } catch (IllegalArgumentException ex) {
                    throw new Refused("bad picture");
                }
                if (IncidentStore.imageType(d) == null) throw new Refused("a picture is not a PNG or JPEG image");
                images.add(d);
            }
        }
        int n = 0;
        String by = "client (" + name + ")";
        for (Clean c : clean) {
            JsonObject session = c.name().equals(SessionInfo.FILE_NAME) ? SessionInfo.parse(c.text()) : null;
            if (session != null) {
                session.addProperty("receivedMs", now);
                session.addProperty("from", name);
                service.setSession(id, session);
            } else service.addLogText(id, ClientUploads.panelName(c.kind(), c.name()), c.text(), by, "bug report");
            n++;
        }
        for (byte[] img : images) {
            store.addImage(id, img);
            n++;
        }
        return n;
    }

    private static String str(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }
}
