package it.habix.confirm;

import java.util.Calendar;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parsing prudente del testo condiviso (ACTION_SEND text/plain).
 *
 * Nessuna dipendenza Android: testabile su JVM (tests/java).
 * Le proposte sono solo suggerimenti da confermare nella schermata:
 * quantità spesa solo con pattern espliciti a inizio/fine riga,
 * data/ora promemoria solo con espressioni italiane riconoscibili.
 * Nel dubbio non si indovina: nome/titolo restano il testo com'è e
 * data/ora cadono sul default dichiarato (domani alle 09:00).
 */
final class ShareParser {

    /** Oltre questa lunghezza il testo condiviso viene troncato. */
    static final int MAX_TEXT = 2000;
    /** Limite nome articolo Smart Basket / titolo Reminder Hub. */
    static final int MAX_TITLE = 80;

    private ShareParser() {
    }

    // ------------------------------------------------------------ testo

    /**
     * Testo unico da subject + text: niente duplicati se l'oggetto è
     * già contenuto nel corpo (tipico dei link condivisi dai browser).
     */
    static String compose(String subject, String text) {
        String body = text == null ? "" : text.trim();
        String head = subject == null ? "" : subject.trim();
        String out;
        if (head.isEmpty() || body.contains(head)) {
            out = body;
        } else if (body.isEmpty()) {
            out = head;
        } else {
            out = head + "\n" + body;
        }
        return out.length() > MAX_TEXT
                ? out.substring(0, MAX_TEXT).trim() : out;
    }

    private static final Pattern URL = Pattern.compile(
            "https?://[^\\s<>\"']+", Pattern.CASE_INSENSITIVE);

    /** Primo link http(s) nel testo, o "" se assente. */
    static String extractUrl(String text) {
        if (text == null) {
            return "";
        }
        Matcher m = URL.matcher(text);
        if (!m.find()) {
            return "";
        }
        String url = m.group();
        // Punteggiatura finale della frase, non parte del link.
        while (!url.isEmpty()
                && ".,;:!?)]}\u00BB\"'".indexOf(
                        url.charAt(url.length() - 1)) >= 0) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    static String firstLine(String text) {
        if (text == null) {
            return "";
        }
        for (String line : text.split("\\R")) {
            String clean = line.trim();
            if (!clean.isEmpty()) {
                return clean;
            }
        }
        return "";
    }

    /** Accorcia a MAX_TITLE su confine di parola; "" se già corto. */
    static String shorten(String value) {
        String clean = value == null ? "" : value.trim();
        if (clean.length() <= MAX_TITLE) {
            return clean;
        }
        String cut = clean.substring(0, MAX_TITLE);
        int space = cut.lastIndexOf(' ');
        if (space > MAX_TITLE / 2) {
            cut = cut.substring(0, space);
        }
        return cut.trim();
    }

    // ------------------------------------------------------------ spesa

    static final class Shopping {
        String name = "";
        int quantity = 1;
        String unit = "";
        boolean parsedQuantity;
        boolean shortened;
    }

    // "2x latte", "2 x latte", "2× latte"
    private static final Pattern QTY_PREFIX_X = Pattern.compile(
            "^(\\d{1,2})\\s*[x\u00D7]\\s+(.+)$",
            Pattern.CASE_INSENSITIVE);
    // "2 kg patate", "1 conf. pasta", "3 pz uova", "1 l latte"
    private static final Pattern QTY_PREFIX_UNIT = Pattern.compile(
            "^(\\d{1,2})\\s*(kg|g|l|pz\\.?|conf\\.?)\\s+(.+)$",
            Pattern.CASE_INSENSITIVE);
    // "2 latte" (solo numero iniziale seguito da testo non numerico)
    private static final Pattern QTY_PREFIX = Pattern.compile(
            "^(\\d{1,2})\\s+([^\\d].*)$");
    // "latte x2", "latte × 2"
    private static final Pattern QTY_SUFFIX_X = Pattern.compile(
            "^(.+?)\\s*[x\u00D7]\\s*(\\d{1,2})$",
            Pattern.CASE_INSENSITIVE);
    // "patate 2 kg", "pasta 1 conf."
    private static final Pattern QTY_SUFFIX_UNIT = Pattern.compile(
            "^(.+?)\\s+(\\d{1,2})\\s*(kg|g|l|pz\\.?|conf\\.?)$",
            Pattern.CASE_INSENSITIVE);

    private static String normalizeUnit(String raw) {
        String unit = raw.toLowerCase(Locale.ITALIAN);
        if (unit.equals("conf")) {
            return "conf.";
        }
        if (unit.equals("pz.")) {
            return "pz";
        }
        return unit;
    }

    /**
     * Proposta spesa dalla prima riga del testo. Un link da solo non
     * è un articolo: nome vuoto, lo scrive l'utente. Se la prima riga
     * è un link ma c'è un oggetto/titolo prima, compose() lo mette
     * già in testa.
     */
    static Shopping parseShopping(String text) {
        Shopping out = new Shopping();
        String line = firstLine(text);
        if (line.isEmpty() || URL.matcher(line).matches()) {
            return out;
        }
        Matcher m = QTY_PREFIX_UNIT.matcher(line);
        if (m.matches()) {
            out.quantity = Integer.parseInt(m.group(1));
            out.unit = normalizeUnit(m.group(2));
            out.name = m.group(3).trim();
            out.parsedQuantity = true;
        } else if ((m = QTY_PREFIX_X.matcher(line)).matches()) {
            out.quantity = Integer.parseInt(m.group(1));
            out.name = m.group(2).trim();
            out.parsedQuantity = true;
        } else if ((m = QTY_SUFFIX_UNIT.matcher(line)).matches()) {
            out.name = m.group(1).trim();
            out.quantity = Integer.parseInt(m.group(2));
            out.unit = normalizeUnit(m.group(3));
            out.parsedQuantity = true;
        } else if ((m = QTY_SUFFIX_X.matcher(line)).matches()) {
            out.name = m.group(1).trim();
            out.quantity = Integer.parseInt(m.group(2));
            out.parsedQuantity = true;
        } else if ((m = QTY_PREFIX.matcher(line)).matches()) {
            out.quantity = Integer.parseInt(m.group(1));
            out.name = m.group(2).trim();
            out.parsedQuantity = true;
        } else {
            out.name = line;
        }
        if (out.quantity < 1 || out.quantity > 99
                || out.name.isEmpty()) {
            // Pattern incoerente: meglio il testo originale intero.
            out.name = line;
            out.quantity = 1;
            out.unit = "";
            out.parsedQuantity = false;
        }
        String shortName = shorten(out.name);
        out.shortened = !shortName.equals(out.name);
        out.name = shortName;
        return out;
    }

    // -------------------------------------------------------- promemoria

    static final class Reminder {
        String title = "";
        String message = "";
        /** Istante proposto (millis); sempre valorizzato. */
        long dueMillis;
        boolean parsedDate;
        boolean parsedTime;
        boolean shortened;
    }

    private static final String[] MONTHS = {
            "gennaio", "febbraio", "marzo", "aprile", "maggio",
            "giugno", "luglio", "agosto", "settembre", "ottobre",
            "novembre", "dicembre"};
    private static final String[] WEEKDAYS = {
            "domenica", "luned\u00EC", "marted\u00EC",
            "mercoled\u00EC", "gioved\u00EC", "venerd\u00EC",
            "sabato"};

    private static final Pattern RELATIVE = Pattern.compile(
            "\\btra\\s+(\\d{1,3})\\s+(minuti|minuto|ore|ora|giorni|giorno)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DAY_WORD = Pattern.compile(
            "\\b(dopodomani|domani|oggi|stasera|stamattina)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern WEEKDAY = Pattern.compile(
            "\\b(?:(prossim[oa])\\s+)?"
                    + "(luned\u00EC|marted\u00EC|mercoled\u00EC|"
                    + "gioved\u00EC|venerd\u00EC|sabato|domenica)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DATE_NUMERIC = Pattern.compile(
            "\\b(\\d{1,2})[/\\-.](\\d{1,2})(?:[/\\-.](\\d{2,4}))?\\b");
    private static final Pattern DATE_MONTH = Pattern.compile(
            "\\b(\\d{1,2})\\s+(" + String.join("|", MONTHS)
                    + ")(?:\\s+(\\d{4}))?\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TIME = Pattern.compile(
            "\\b(?:alle|ore|h)\\s*(\\d{1,2})(?:[:.](\\d{2}))?\\b"
                    + "|\\b(\\d{1,2}):(\\d{2})\\b",
            Pattern.CASE_INSENSITIVE);

    /**
     * Proposta promemoria: titolo dalla prima riga (frammenti di
     * data/ora riconosciuti rimossi solo se resta un titolo sensato),
     * link e righe successive nel messaggio, data/ora suggerite.
     * Senza data né ora: domani alle 09:00, da confermare a video.
     */
    static Reminder parseReminder(String text, long nowMillis) {
        Reminder out = new Reminder();
        String body = text == null ? "" : text.trim();
        String url = extractUrl(body);

        Calendar due = Calendar.getInstance();
        due.setTimeInMillis(nowMillis);
        due.set(Calendar.SECOND, 0);
        due.set(Calendar.MILLISECOND, 0);

        String titleSource = firstLine(body);
        String stripped = titleSource;

        Matcher rel = RELATIVE.matcher(body);
        if (rel.find()) {
            int amount = Integer.parseInt(rel.group(1));
            String unit = rel.group(2).toLowerCase(Locale.ITALIAN);
            if (unit.startsWith("minut")) {
                due.add(Calendar.MINUTE, amount);
            } else if (unit.startsWith("or")) {
                due.add(Calendar.HOUR_OF_DAY, amount);
            } else {
                due.add(Calendar.DAY_OF_YEAR, amount);
                due.set(Calendar.HOUR_OF_DAY, 9);
                due.set(Calendar.MINUTE, 0);
            }
            out.parsedDate = true;
            out.parsedTime = !unit.startsWith("giorn");
            stripped = removeFragment(stripped, rel.group());
        } else {
            boolean hasDate = false;
            Matcher day = DAY_WORD.matcher(body);
            Matcher weekday = WEEKDAY.matcher(body);
            Matcher numeric = DATE_NUMERIC.matcher(body);
            Matcher month = DATE_MONTH.matcher(body);
            if (day.find()) {
                String word = day.group(1)
                        .toLowerCase(Locale.ITALIAN);
                if (word.equals("domani")) {
                    due.add(Calendar.DAY_OF_YEAR, 1);
                } else if (word.equals("dopodomani")) {
                    due.add(Calendar.DAY_OF_YEAR, 2);
                }
                hasDate = true;
                stripped = removeFragment(stripped, day.group());
                if (word.equals("stasera")) {
                    due.set(Calendar.HOUR_OF_DAY, 20);
                    due.set(Calendar.MINUTE, 0);
                    out.parsedTime = true;
                } else if (word.equals("stamattina")) {
                    due.set(Calendar.HOUR_OF_DAY, 9);
                    due.set(Calendar.MINUTE, 0);
                    out.parsedTime = true;
                }
            } else if (weekday.find()) {
                int target = Calendar.SUNDAY;
                String name = weekday.group(2)
                        .toLowerCase(Locale.ITALIAN);
                for (int i = 0; i < WEEKDAYS.length; i++) {
                    if (WEEKDAYS[i].equals(name)) {
                        target = i + 1;
                        break;
                    }
                }
                int delta = (target - due.get(Calendar.DAY_OF_WEEK)
                        + 7) % 7;
                if (delta == 0 || weekday.group(1) != null) {
                    // "venerdì" detto di venerdì = il prossimo;
                    // "prossimo venerdì" = sempre la settimana dopo
                    // se è già passato o è oggi.
                    if (delta == 0) {
                        delta = 7;
                    }
                }
                due.add(Calendar.DAY_OF_YEAR, delta);
                hasDate = true;
                stripped = removeFragment(stripped, weekday.group());
            } else if (numeric.find()) {
                hasDate = applyDate(due, numeric.group(1),
                        numeric.group(2), numeric.group(3),
                        nowMillis);
                if (hasDate) {
                    stripped = removeFragment(
                            stripped, numeric.group());
                }
            } else if (month.find()) {
                int monthIndex = 0;
                String name = month.group(2)
                        .toLowerCase(Locale.ITALIAN);
                for (int i = 0; i < MONTHS.length; i++) {
                    if (MONTHS[i].equals(name)) {
                        monthIndex = i + 1;
                        break;
                    }
                }
                hasDate = applyDate(due, month.group(1),
                        String.valueOf(monthIndex), month.group(3),
                        nowMillis);
                if (hasDate) {
                    stripped = removeFragment(stripped, month.group());
                }
            }
            out.parsedDate = hasDate;

            Matcher time = TIME.matcher(body);
            if (time.find()) {
                int hour = Integer.parseInt(time.group(1) != null
                        ? time.group(1) : time.group(3));
                String minuteRaw = time.group(1) != null
                        ? time.group(2) : time.group(4);
                int minute = minuteRaw == null
                        ? 0 : Integer.parseInt(minuteRaw);
                if (hour <= 23 && minute <= 59) {
                    due.set(Calendar.HOUR_OF_DAY, hour);
                    due.set(Calendar.MINUTE, minute);
                    out.parsedTime = true;
                    stripped = removeFragment(
                            stripped, time.group());
                }
            }
            if (!out.parsedTime) {
                due.set(Calendar.HOUR_OF_DAY, 9);
                due.set(Calendar.MINUTE, 0);
            }
            if (!hasDate) {
                // Solo ora (o niente): oggi se è ancora davanti,
                // altrimenti domani. Senza nulla: domani 09:00.
                if (due.getTimeInMillis() <= nowMillis) {
                    due.add(Calendar.DAY_OF_YEAR, 1);
                }
            }
        }
        out.dueMillis = due.getTimeInMillis();

        String title = stripped.trim();
        if (title.length() < 3 || URL.matcher(title).matches()) {
            title = titleSource;
        }
        if (URL.matcher(title).matches()) {
            title = "";
        }
        String shortTitle = shorten(title);
        out.shortened = !shortTitle.equals(title);
        out.title = shortTitle;

        // Messaggio: link + righe dopo la prima, senza ripetere il
        // titolo. Limite Reminder Hub: 300 caratteri (validato in UI).
        StringBuilder message = new StringBuilder();
        String[] lines = body.split("\\R");
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty() || line.equals(out.title)) {
                continue;
            }
            if (message.length() > 0) {
                message.append("\n");
            }
            message.append(line);
        }
        if (!url.isEmpty() && message.indexOf(url) < 0
                && !url.equals(titleSource)) {
            if (message.length() > 0) {
                message.append("\n");
            }
            message.append(url);
        }
        out.message = message.toString().trim();
        if (out.message.length() > 300) {
            out.message = out.message.substring(0, 300).trim();
        }
        return out;
    }

    private static boolean applyDate(Calendar due, String dayRaw,
                                     String monthRaw, String yearRaw,
                                     long nowMillis) {
        try {
            int day = Integer.parseInt(dayRaw);
            int month = Integer.parseInt(monthRaw);
            if (day < 1 || day > 31 || month < 1 || month > 12) {
                return false;
            }
            int year = due.get(Calendar.YEAR);
            if (yearRaw != null) {
                year = Integer.parseInt(yearRaw);
                if (year < 100) {
                    year += 2000;
                }
            }
            Calendar candidate = (Calendar) due.clone();
            candidate.set(Calendar.YEAR, year);
            candidate.set(Calendar.MONTH, month - 1);
            candidate.set(Calendar.DAY_OF_MONTH, day);
            // Data inesistente (31/02): Calendar la sposterebbe.
            if (candidate.get(Calendar.DAY_OF_MONTH) != day
                    || candidate.get(Calendar.MONTH) != month - 1) {
                return false;
            }
            if (yearRaw == null
                    && candidate.getTimeInMillis()
                            < nowMillis - 24L * 3600 * 1000) {
                // Senza anno e già passata da più di un giorno:
                // si intende l'anno prossimo.
                candidate.add(Calendar.YEAR, 1);
            }
            due.setTimeInMillis(candidate.getTimeInMillis());
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static String removeFragment(String title, String fragment) {
        int index = title.toLowerCase(Locale.ITALIAN)
                .indexOf(fragment.toLowerCase(Locale.ITALIAN));
        if (index < 0) {
            return title;
        }
        String out = (title.substring(0, index)
                + title.substring(index + fragment.length()))
                .replaceAll("\\s+", " ")
                .replaceAll("^[\\s,;:\\-\\u2013]+", "")
                .replaceAll("[\\s,;:\\-\\u2013]+$", "")
                .trim();
        return out;
    }
}
