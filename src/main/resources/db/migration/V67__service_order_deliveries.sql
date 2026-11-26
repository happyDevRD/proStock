-- Entrega digital (fase 4): el cliente ve y descarga los archivos de «4 Final» cuando la orden
-- está Lista y sin saldo. Un acceso por orden; vence a los 15 días y el estudio puede reactivarlo.
CREATE TABLE IF NOT EXISTS service_order_deliveries (
    id                 BIGSERIAL PRIMARY KEY,
    service_order_id   BIGINT       NOT NULL UNIQUE REFERENCES service_orders (id) ON DELETE CASCADE,
    token              VARCHAR(64)  NOT NULL UNIQUE,
    username           VARCHAR(60)  NOT NULL UNIQUE,
    password_hash      VARCHAR(100) NOT NULL,
    failed_attempts    INT          NOT NULL DEFAULT 0,
    locked_until       TIMESTAMP,
    expires_at         TIMESTAMP    NOT NULL,
    revoked_at         TIMESTAMP,
    last_login_at      TIMESTAMP,
    last_login_method  VARCHAR(20),
    last_login_device  VARCHAR(80),
    first_download_at  TIMESTAMP,
    last_download_at   TIMESTAMP,
    file_downloads     INT          NOT NULL DEFAULT 0,
    zip_downloads      INT          NOT NULL DEFAULT 0,
    created_by         VARCHAR(100),
    created_at         TIMESTAMP    NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMP    NOT NULL DEFAULT NOW()
);
