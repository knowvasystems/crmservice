-- =====================================================================================================
-- CRM (wacrm) - shared rows. Re-running it is harmless (ON CONFLICT DO NOTHING).
-- Tenant: acme, schema acmedata. Its tenant uuid is fixed here so dev, test and the VM agree.
-- Channel numbers (common.channel_number) are added once the Meta phone_number_id and the ExoPhone are known.
-- =====================================================================================================
INSERT INTO common.tenant_schemas (tenant_id, schema_name, status, activated_at, display_name)
VALUES ('b7e2c0a4-6f1d-4a3e-9c5b-0a0c0ac0ffee', 'raghavandata', 'ACTIVE', now(), 'Raghavan Naturopathy')
ON CONFLICT (tenant_id) DO NOTHING;
