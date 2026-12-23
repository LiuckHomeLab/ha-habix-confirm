package it.habix.confirm;

import java.util.Calendar;

/**
 * Test JVM del parsing Condividi, senza Android ne' JUnit.
 * Esecuzione (toolchain locale fuori dal repo):
 *   javac -encoding UTF-8 -d /tmp/share-test \
 *     app/src/main/java/it/habix/confirm/ShareParser.java \
 *     tests/java/ShareParserTest.java
 *   java -cp /tmp/share-test it.habix.confirm.ShareParserTest
 */
public final class ShareParserTest {

    private static int checks;

    private ShareParserTest() {
    }

    private static void eq(Object expected, Object actual, String label) {
        checks++;
        if (expected == null ? actual != null
                : !expected.equals(actual)) {
            throw new AssertionError(label + ": atteso <" + expected
                    + "> ottenuto <" + actual + ">");
        }
    }

    private static void isTrue(boolean value, String label) {
        checks++;
        if (!value) {
            throw new AssertionError(label);
        }
    }

    private static long at(int year, int month, int day, int hour,
                           int minute) {
        Calendar c = Calendar.getInstance();
        c.clear();
        c.set(year, month - 1, day, hour, minute, 0);
        return c.getTimeInMillis();
    }

    private static String fmt(long millis) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(millis);
        return String.format("%04d-%02d-%02d %02d:%02d",
                c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1,
                c.get(Calendar.DAY_OF_MONTH),
                c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE));
    }

    public static void main(String[] args) {
        // compose: subject duplicato nel corpo non si ripete.
        eq("Titolo\nhttps://example.com/a",
                ShareParser.compose("Titolo",
                        "Titolo\nhttps://example.com/a"),
                "compose duplicato");
        eq("Oggetto\nCorpo",
                ShareParser.compose("Oggetto", "Corpo"),
                "compose unione");
        eq("Solo corpo", ShareParser.compose(null, " Solo corpo "),
                "compose senza subject");
        eq("https://example.com/x",
                ShareParser.extractUrl(
                        "Guarda (https://example.com/x)."),
                "url punteggiatura");

        // Spesa: pattern espliciti.
        ShareParser.Shopping s = ShareParser.parseShopping("2x latte");
        eq("latte", s.name, "2x nome");
        eq(2, s.quantity, "2x quantita");
        s = ShareParser.parseShopping("2 kg patate");
        eq("patate", s.name, "kg nome");
        eq(2, s.quantity, "kg quantita");
        eq("kg", s.unit, "kg unita");
        s = ShareParser.parseShopping("pasta 1 conf.");
        eq("pasta", s.name, "conf nome");
        eq("conf.", s.unit, "conf unita");
        s = ShareParser.parseShopping("uova \u00D7 3");
        eq("uova", s.name, "suffix nome");
        eq(3, s.quantity, "suffix quantita");
        s = ShareParser.parseShopping("3 mele");
        eq("mele", s.name, "numero nome");
        eq(3, s.quantity, "numero quantita");
        // Prudenza: nessun pattern, testo intero, quantita 1.
        s = ShareParser.parseShopping("Latte senza lattosio");
        eq("Latte senza lattosio", s.name, "nome intero");
        eq(1, s.quantity, "quantita default");
        isTrue(!s.parsedQuantity, "nessun parsing inventato");
        // 500 g: fuori limite API (max 99), resta nel nome.
        s = ShareParser.parseShopping("500 g farina");
        eq("500 g farina", s.name, "500g nel nome");
        eq(1, s.quantity, "500g quantita 1");
        // Solo link: nessun articolo inventato.
        s = ShareParser.parseShopping("https://example.com/ricetta");
        eq("", s.name, "link non e articolo");
        // Prima riga titolo, link sotto: nome dal titolo.
        s = ShareParser.parseShopping(
                "Pane integrale\nhttps://example.com");
        eq("Pane integrale", s.name, "titolo prima riga");

        // Promemoria: "ora" fissata mercoledi 23/12/2026 21:00.
        long now = at(2026, 12, 23, 21, 0);
        ShareParser.Reminder r = ShareParser.parseReminder(
                "Chiamare dentista domani alle 18:30", now);
        eq("Chiamare dentista", r.title, "titolo ripulito");
        eq("2026-12-24 18:30", fmt(r.dueMillis), "domani 18:30");
        isTrue(r.parsedDate && r.parsedTime, "data/ora riconosciute");

        r = ShareParser.parseReminder("Pagare bolletta", now);
        eq("2026-12-24 09:00", fmt(r.dueMillis), "default domani 9");
        isTrue(!r.parsedDate && !r.parsedTime, "default dichiarato");

        r = ShareParser.parseReminder("Riunione venerd\u00EC ore 10",
                now);
        eq("2026-12-25 10:00", fmt(r.dueMillis), "venerdi ore 10");
        eq("Riunione", r.title, "titolo venerdi");

        r = ShareParser.parseReminder("Scadenza 15/01/2027 alle 9",
                now);
        eq("2027-01-15 09:00", fmt(r.dueMillis), "data numerica");

        r = ShareParser.parseReminder("Compleanno 3 maggio", now);
        eq("2027-05-03 09:00", fmt(r.dueMillis),
                "mese senza anno futuro");

        r = ShareParser.parseReminder("Tra 2 ore ritirare pacco", now);
        eq("2026-12-23 23:00", fmt(r.dueMillis), "tra 2 ore");

        r = ShareParser.parseReminder("Alle 8 sveglia", now);
        eq("2026-12-24 08:00", fmt(r.dueMillis),
                "ora passata -> domani");

        // Link: titolo dal subject, link nel messaggio.
        r = ShareParser.parseReminder(
                "Ricetta torta\nhttps://example.com/torta", now);
        eq("Ricetta torta", r.title, "titolo link");
        eq("https://example.com/torta", r.message, "link messaggio");

        // Data inesistente: non inventata.
        r = ShareParser.parseReminder("Evento 31/02/2027", now);
        isTrue(!r.parsedDate, "31/02 non valida");

        System.out.println("ShareParserTest: OK (" + checks
                + " controlli)");
    }
}
