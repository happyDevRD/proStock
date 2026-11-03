-- Facturación electrónica (e-CF, Ley 32-23) a través de un proveedor certificado (MSeller).
-- Ver documentacion/ecf-mseller.md.

-- Cada comprobante electrónico que hay que enviar a la DGII: se guarda primero (bandeja de
-- salida) y conserva la respuesta del proveedor y de la DGII.
CREATE TABLE IF NOT EXISTS ecf_documents (
    id               BIGSERIAL PRIMARY KEY,
    sale_id          BIGINT REFERENCES sales(id) ON DELETE RESTRICT,
    credit_note_id   BIGINT REFERENCES credit_notes(id) ON DELETE RESTRICT,
    tipo_ecf         VARCHAR(2)   NOT NULL,
    encf             VARCHAR(13)  NOT NULL,
    -- TesteCF, CerteCF o eCF (producción); un mismo e-NCF puede probarse en un entorno y emitirse en otro
    environment      VARCHAR(10)  NOT NULL,
    -- JSON enviado al proveedor (mismo esquema que el XML de la DGII)
    payload          TEXT         NOT NULL,
    -- PENDING, SENDING, SIGNED, ACCEPTED, ACCEPTED_CONDITIONAL, REJECTED, FAILED, SIMULATED
    status           VARCHAR(25)  NOT NULL,
    status_detail    VARCHAR(1000),
    -- Estado tal como lo devuelve el proveedor ("En Cola", "Aceptado", …)
    provider_status  VARCHAR(40),
    track_id         VARCHAR(64),
    security_code    VARCHAR(10),
    qr_url           VARCHAR(1000),
    signed_at        TIMESTAMP,
    attempts         INT          NOT NULL DEFAULT 0,
    next_attempt_at  TIMESTAMPTZ,
    polls            INT          NOT NULL DEFAULT 0,
    next_poll_at     TIMESTAMPTZ,
    created_by       VARCHAR(100),
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_ecf_documents_source CHECK ((sale_id IS NULL) <> (credit_note_id IS NULL)),
    CONSTRAINT uq_ecf_documents_encf UNIQUE (environment, encf)
);

CREATE INDEX IF NOT EXISTS idx_ecf_documents_outbox ON ecf_documents (status, next_attempt_at);
CREATE INDEX IF NOT EXISTS idx_ecf_documents_poll ON ecf_documents (status, next_poll_at);
CREATE INDEX IF NOT EXISTS idx_ecf_documents_sale ON ecf_documents (sale_id);
CREATE INDEX IF NOT EXISTS idx_ecf_documents_credit_note ON ecf_documents (credit_note_id);

-- La nota de crédito electrónica también lleva código de seguridad y QR en su representación impresa.
ALTER TABLE credit_notes ADD COLUMN IF NOT EXISTS codigo_seguridad VARCHAR(10);
ALTER TABLE credit_notes ADD COLUMN IF NOT EXISTS qr_payload_url VARCHAR(1000);
ALTER TABLE credit_notes ADD COLUMN IF NOT EXISTS fecha_firma TIMESTAMP;
