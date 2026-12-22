package com.company.project.service.cleaning;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

final class FieldEventNames {
    private static final Properties LABELS = new Properties();
    static {
        try (var in = FieldEventNames.class.getResourceAsStream("/plc-events.properties")) {
            if (in == null) throw new FileNotFoundException("plc-events.properties");
            LABELS.load(new InputStreamReader(in, StandardCharsets.UTF_8));
        } catch (IOException ex) { throw new UncheckedIOException(ex); }
    }

    static String label(String symbol) {
        return symbol==null?"":LABELS.getProperty(symbol.strip().toUpperCase(java.util.Locale.ROOT),"");
    }
}
