-- =====================================================================================================
-- CRM (wacrm) - common schema. Run by deploy-crm-db.ps1 before anything else.
-- Copied DDL from School ERP's database/master/01_common_schema.sql (tenant_schemas, scheduled_job_lock),
-- then the CRM's own tables. Run once per database; the deploy script never drops anything.

-- pgcrypto: crypt() and gen_salt() for the development seed (master/04)
CREATE EXTENSION IF NOT EXISTS pgcrypto;
-- btree_gist: the no-overlap constraint on appointments (installed in public, so tenant schemas can use it)
CREATE EXTENSION IF NOT EXISTS btree_gist SCHEMA public;
-- =====================================================================================================
CREATE SCHEMA IF NOT EXISTS common;

-- Copy from School ERP's database/master/01_common_schema.sql:
--   common.tenant_schemas      (tenant_id, schema_name, status, created_at, activated_at)
--   common.scheduled_job_lock  (used by ms-core JobLock)

-- ===== auth =====
CREATE TABLE common.users (
    id             uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id      varchar(100) NOT NULL,
    name           text         NOT NULL,
    email          text         NOT NULL UNIQUE,
    phone_e164     text         UNIQUE,                 -- rep's mobile, used by Exotel to ring
    password_hash  text         NOT NULL,               -- BCrypt
    role           text         NOT NULL CHECK (role IN ('REP','MANAGER','ADMIN')),
    active         boolean      NOT NULL DEFAULT true,
    photo_key      text,                                -- profile photo in the file store (ms-core FileUploads)
    must_change_password      boolean     NOT NULL DEFAULT false,  -- signed in with a temporary password: choose a new one first
    temp_password_expires_at  timestamptz,                         -- when a temporary password stops working
    token_version             int         NOT NULL DEFAULT 0,      -- a reset or deactivation bumps it: older tokens are refused
    last_login_at             timestamptz,
    theme                     varchar(20) NOT NULL DEFAULT 'system'  -- the web app's look (docs/plans/13-themes.md)
                              CHECK (theme IN ('system','indigo','teal','cosmic-light')),
    created_at     timestamptz  NOT NULL DEFAULT now()
);

-- ===== who changed which user, and when (no passwords) =====
CREATE TABLE common.user_audit (
    id          uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id   varchar(100) NOT NULL,
    actor_id    uuid,
    target_id   uuid         NOT NULL,
    action      text         NOT NULL CHECK (action IN ('CREATED','RESET','DEACTIVATED','REACTIVATED','ROLE_CHANGED','PASSWORD_CHANGED','DETAILS_CHANGED','PASSWORD_RECOVERED')),
    created_at  timestamptz  NOT NULL DEFAULT now()
);
CREATE INDEX ix_user_audit_target ON common.user_audit(target_id, created_at);

-- ===== forgot password: a 6-digit code sent on WhatsApp (only its BCrypt hash is stored; plan 12, Phase 3) =====
CREATE TABLE common.password_recovery (
    id           uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id      uuid         NOT NULL REFERENCES common.users(id) ON DELETE CASCADE,
    tenant_id    varchar(100) NOT NULL,
    code_hash    text         NOT NULL,
    attempts     int          NOT NULL DEFAULT 0,
    expires_at   timestamptz  NOT NULL,
    consumed_at  timestamptz,
    created_at   timestamptz  NOT NULL DEFAULT now()
);
CREATE INDEX ix_password_recovery_user ON common.password_recovery(user_id, created_at);

-- ===== channel: which tenant a number belongs to (webhooks carry no token) =====
CREATE TABLE common.channel_number (
    provider     text         NOT NULL CHECK (provider IN ('WHATSAPP','EXOTEL')),
    external_id  text         NOT NULL,   -- WhatsApp phone_number_id, or the ExoPhone in E.164
    tenant_id    varchar(100) NOT NULL,
    label        text,
    PRIMARY KEY (provider, external_id)
);

-- Tenant registry read by ms-core (TenancyRoutingFilter / TenantSchemaResolver). Copied from School ERP.
CREATE TABLE IF NOT EXISTS common.tenant_schemas (
    tenant_id    character varying(100) NOT NULL,
    schema_name  character varying(63)  NOT NULL,
    status       character varying(20)  NOT NULL,
    created_at   timestamp with time zone NOT NULL DEFAULT now(),
    activated_at timestamp with time zone,
    display_name varchar(120),
    CONSTRAINT tenant_schemas_pkey PRIMARY KEY (tenant_id),
    CONSTRAINT tenant_schemas_schema_name_key UNIQUE (schema_name)
);

-- Scheduled jobs run once across instances (ms-core JobLock). Copied from School ERP.
CREATE TABLE IF NOT EXISTS common.scheduled_job_lock (
    job_name   character varying(100) NOT NULL,
    lock_until timestamp(6) with time zone NOT NULL,
    locked_at  timestamp(6) with time zone NOT NULL,
    locked_by  character varying(255) NOT NULL,
    CONSTRAINT scheduled_job_lock_pkey PRIMARY KEY (job_name)
);

-- ===== channel settings: the Meta app and Exotel secrets (encrypted; see docs/plans/09-channel-settings.md) =====
-- App-level values the public webhooks check before any tenant is known. value_enc is "v1:<iv>:<ciphertext+tag>" (AES-256-GCM).
CREATE TABLE common.channel_secret (
    provider    text        NOT NULL CHECK (provider IN ('WHATSAPP','EXOTEL')),
    name        text        NOT NULL CHECK (name IN ('app_id','app_secret','verify_token','url_secret')),
    value_enc   text        NOT NULL,
    previous_enc   text,                  -- the value before the last rotation, still accepted until previous_until
    previous_until timestamptz,
    updated_by  uuid        NOT NULL REFERENCES common.users(id),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (provider, name)
);

-- ===== channel settings that are not secrets: the public address the webhook and Exotel URLs are built from =====
CREATE TABLE common.channel_setting (
    name        text        PRIMARY KEY CHECK (name IN ('public_url', 'billing_template_outside_window', 'billing_spend_alert')),
    value       text        NOT NULL,
    updated_by  uuid        NOT NULL REFERENCES common.users(id),
    updated_at  timestamptz NOT NULL DEFAULT now()
);

-- ===== WhatsApp Business Account -> tenant, for template status webhooks (migration 2026-12-09-waba-tenant.sql) =====
CREATE TABLE IF NOT EXISTS common.waba_tenant (
    waba_id    text         PRIMARY KEY,
    tenant_id  varchar(100) NOT NULL
);
