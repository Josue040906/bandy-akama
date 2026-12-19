package com.bandyakama.documentation;

import java.time.LocalDate;

/** Un passage d'un document en vigueur ; embedding est nul tant qu'il n'est pas calculé. */
public record Passage(
        String title,
        String nature,
        String organization,
        String officialReference,
        String version,
        LocalDate validFrom,
        LocalDate validTo,
        String section,
        String content,
        float[] embedding
) {
}
