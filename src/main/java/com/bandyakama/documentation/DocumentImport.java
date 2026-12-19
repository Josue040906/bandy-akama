package com.bandyakama.documentation;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;

/** Une version d'un texte à publier ; content est en Markdown, une section par titre « ## ». */
public record DocumentImport(
        @NotBlank @Size(max = 50) String version,
        @NotBlank @Size(max = 300) String title,
        @NotBlank
        @Pattern(regexp = "TEXTE_OFFICIEL|PROCEDURE_INTERNE|REGLE_APPLICATION|GUIDE")
        String nature,
        @NotBlank @Size(max = 100) String domain,
        @Size(max = 200) String organization,
        @Size(max = 200) String officialReference,
        LocalDate validFrom,
        LocalDate validTo,
        @NotBlank @Size(max = 500_000) String content
) {
}
