package com.bandyakama.documentation;

import java.util.ArrayList;
import java.util.List;

/**
 * Découpe un texte Markdown : un passage par titre « ## ». Une section trop
 * longue est coupée entre deux paragraphes, jamais au milieu d'un tableau.
 */
final class PassageSplitter {
    static final int MAX_CHARACTERS = 3_000;

    record Section(String title, String content) {
    }

    private PassageSplitter() {
    }

    static List<Section> split(String documentTitle, String markdown) {
        List<Section> sections = new ArrayList<>();
        String title = documentTitle;
        StringBuilder body = new StringBuilder();
        for (String line : markdown.replace("\uFEFF", "").replace("\r\n", "\n").split("\n")) {
            if (line.startsWith("## ")) {
                addSection(sections, title, body);
                title = line.substring(3).strip();
            } else if (!line.startsWith("# ")) {
                body.append(line).append('\n');
            }
        }
        addSection(sections, title, body);
        return sections;
    }

    private static void addSection(List<Section> sections, String title, StringBuilder body) {
        // Un lien vers un autre fichier ne sert pas dans une réponse : seul son texte reste.
        String text = body.toString().replaceAll("\\[([^\\]]+)]\\([^)]*\\)", "$1").strip();
        body.setLength(0);
        StringBuilder part = new StringBuilder();
        for (String paragraph : text.split("\n{2,}")) {
            if (!part.isEmpty() && part.length() + paragraph.length() > MAX_CHARACTERS) {
                sections.add(new Section(title, part.toString()));
                part.setLength(0);
            }
            if (!part.isEmpty()) {
                part.append("\n\n");
            }
            part.append(paragraph);
        }
        if (!part.toString().isBlank()) {
            sections.add(new Section(title, part.toString()));
        }
    }
}
