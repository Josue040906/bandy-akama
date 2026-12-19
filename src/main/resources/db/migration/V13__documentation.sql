-- Documentation consultable par l'assistant. Une ligne de bandy_document est une
-- version d'un texte ; elle est découpée en passages, un par section.
-- La version en vigueur se déduit des dates : aucun statut à tenir à jour.
-- Le vecteur est une colonne ordinaire (nombres sur 4 octets) : pas d'extension.
CREATE TABLE IF NOT EXISTS bandy_document (
    id UUID PRIMARY KEY,
    code VARCHAR(100) NOT NULL,
    version VARCHAR(50) NOT NULL,
    title VARCHAR(300) NOT NULL,
    nature VARCHAR(30) NOT NULL
        CHECK (nature IN ('TEXTE_OFFICIEL', 'PROCEDURE_INTERNE', 'REGLE_APPLICATION', 'GUIDE')),
    domain VARCHAR(100) NOT NULL,
    organization VARCHAR(200),
    official_reference VARCHAR(200),
    valid_from DATE,
    valid_to DATE,
    withdrawn_at TIMESTAMP WITH TIME ZONE,
    imported_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (code, version)
);

CREATE TABLE IF NOT EXISTS bandy_document_passage (
    document_id UUID NOT NULL REFERENCES bandy_document(id) ON DELETE CASCADE,
    position INTEGER NOT NULL,
    section VARCHAR(300) NOT NULL,
    content TEXT NOT NULL,
    content_hash VARCHAR(64) NOT NULL,
    embedding BYTEA,
    embedding_model VARCHAR(100),
    PRIMARY KEY (document_id, position)
);
