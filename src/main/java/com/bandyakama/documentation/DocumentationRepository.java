package com.bandyakama.documentation;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.nio.ByteBuffer;
import java.sql.Date;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Repository
public class DocumentationRepository {
    /** Un passage prêt à enregistrer ; embedding peut être nul. */
    record NewPassage(String section, String content, String hash, float[] embedding) {
    }

    public record DocumentSummary(
            String code, String version, String title, String nature, String domain,
            LocalDate validFrom, LocalDate validTo, boolean withdrawn, int passages, int withoutVector
    ) {
    }

    private final JdbcTemplate jdbcTemplate;

    public DocumentationRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** Les vecteurs déjà calculés par ce modèle, par empreinte de texte : ils ne sont pas redemandés. */
    Map<String, float[]> knownVectors(String code, String model) {
        Map<String, float[]> result = new HashMap<>();
        jdbcTemplate.query("""
                SELECT p.content_hash, p.embedding
                FROM bandy_document_passage p JOIN bandy_document d ON d.id = p.document_id
                WHERE d.code = ? AND p.embedding_model = ? AND p.embedding IS NOT NULL
                """,
                resultSet -> {
                    result.put(resultSet.getString("content_hash"), toVector(resultSet.getBytes("embedding")));
                }, code, model);
        return result;
    }

    /** Publie une version ; la même version importée à nouveau remplace son texte. */
    @Transactional
    void publish(String code, DocumentImport document, List<NewPassage> passages, String model) {
        jdbcTemplate.update("DELETE FROM bandy_document WHERE code = ? AND version = ?", code, document.version());
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO bandy_document (id, code, version, title, nature, domain,
                    organization, official_reference, valid_from, valid_to)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id, code, document.version(), document.title(), document.nature(), document.domain(),
                document.organization(), document.officialReference(),
                toDate(document.validFrom()), toDate(document.validTo()));
        for (int position = 0; position < passages.size(); position++) {
            NewPassage passage = passages.get(position);
            jdbcTemplate.update("""
                    INSERT INTO bandy_document_passage (document_id, position, section, content,
                        content_hash, embedding, embedding_model)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """,
                    id, position, passage.section(), passage.content(), passage.hash(),
                    toBytes(passage.embedding()), passage.embedding() == null ? null : model);
        }
    }

    /** Les passages en vigueur ce jour-là : pour chaque document, sa version la plus récente. */
    List<Passage> inForce(LocalDate day, String domain, String model) {
        return jdbcTemplate.query("""
                SELECT d.title, d.nature, d.organization, d.official_reference,
                       d.version, d.valid_from, d.valid_to, p.section, p.content,
                       CASE WHEN p.embedding_model = ? THEN p.embedding END AS embedding
                FROM (
                    SELECT v.*, ROW_NUMBER() OVER (PARTITION BY v.code
                        ORDER BY COALESCE(v.valid_from, DATE '0001-01-01') DESC, v.imported_at DESC) AS version_rank
                    FROM bandy_document v
                    WHERE v.withdrawn_at IS NULL
                        AND (v.valid_from IS NULL OR v.valid_from <= ?)
                        AND (v.valid_to IS NULL OR v.valid_to >= ?)
                ) d JOIN bandy_document_passage p ON p.document_id = d.id
                WHERE d.version_rank = 1 AND (CAST(? AS VARCHAR) IS NULL OR d.domain = ?)
                ORDER BY d.code, p.position
                """,
                (resultSet, rowNumber) -> new Passage(
                        resultSet.getString("title"),
                        resultSet.getString("nature"),
                        resultSet.getString("organization"),
                        resultSet.getString("official_reference"),
                        resultSet.getString("version"),
                        resultSet.getObject("valid_from", LocalDate.class),
                        resultSet.getObject("valid_to", LocalDate.class),
                        resultSet.getString("section"),
                        resultSet.getString("content"),
                        toVector(resultSet.getBytes("embedding"))
                ),
                model, toDate(day), toDate(day), domain, domain);
    }

    public List<DocumentSummary> list() {
        return jdbcTemplate.query("""
                SELECT d.code, d.version, d.title, d.nature, d.domain, d.valid_from, d.valid_to, d.withdrawn_at,
                       (SELECT COUNT(*) FROM bandy_document_passage p WHERE p.document_id = d.id) AS passages,
                       (SELECT COUNT(*) FROM bandy_document_passage p
                        WHERE p.document_id = d.id AND p.embedding IS NULL) AS without_vector
                FROM bandy_document d ORDER BY d.code, d.imported_at DESC
                """,
                (resultSet, rowNumber) -> new DocumentSummary(
                        resultSet.getString("code"), resultSet.getString("version"),
                        resultSet.getString("title"), resultSet.getString("nature"), resultSet.getString("domain"),
                        resultSet.getObject("valid_from", LocalDate.class),
                        resultSet.getObject("valid_to", LocalDate.class),
                        resultSet.getTimestamp("withdrawn_at") != null,
                        resultSet.getInt("passages"), resultSet.getInt("without_vector")));
    }

    /** Retire toutes les versions d'un document : elles restent en base, mais ne sont plus consultées. */
    public boolean withdraw(String code) {
        return jdbcTemplate.update("""
                UPDATE bandy_document SET withdrawn_at = CURRENT_TIMESTAMP
                WHERE code = ? AND withdrawn_at IS NULL
                """, code) > 0;
    }

    private static Date toDate(LocalDate date) {
        return date == null ? null : Date.valueOf(date);
    }

    private static byte[] toBytes(float[] vector) {
        if (vector == null) {
            return null;
        }
        ByteBuffer buffer = ByteBuffer.allocate(vector.length * Float.BYTES);
        buffer.asFloatBuffer().put(vector);
        return buffer.array();
    }

    private static float[] toVector(byte[] bytes) {
        if (bytes == null) {
            return null;
        }
        float[] vector = new float[bytes.length / Float.BYTES];
        ByteBuffer.wrap(bytes).asFloatBuffer().get(vector);
        return vector;
    }
}
