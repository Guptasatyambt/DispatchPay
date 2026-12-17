-- M12: offline sync change log.
--
-- Every insert, update or delete of a synced record (products, customers, godowns, orders,
-- dispatches, returns, and their child rows) appends a row to sync_change in the same transaction,
-- by trigger, whatever code path made the change (API, sync command, import, voice). A child row's
-- change is logged as a change of its parent. Rows carry the godown of godown-scoped records (an
-- update that moves a record to another godown is logged for both, so readers of the old godown
-- learn it left). Permission and godown-scope changes of a member are logged as SCOPE rows for that
-- member alone.
--
-- seq orders the changes of one business. It is assigned at commit by a deferred trigger that takes
-- the business's counter row, so seq order is commit order: a reader that has seen seq N has seen
-- every change numbered below N, and a cursor never skips a change that committed late. The feed
-- returns the current state of each changed record, so repeated rows of one record are harmless;
-- rows of one transaction are de-duplicated as they are written.

CREATE TABLE sync_counter (
    business_id     UUID    PRIMARY KEY REFERENCES business (id),
    last_seq        BIGINT  NOT NULL,
    -- Changes numbered up to here were pruned; a cursor below it must resync from a snapshot.
    pruned_through  BIGINT  NOT NULL DEFAULT 0
);

CREATE TABLE sync_change (
    id            BIGSERIAL    PRIMARY KEY,
    business_id   UUID         NOT NULL,
    -- NULL until the writing transaction commits.
    seq           BIGINT,
    -- GODOWN, PRODUCT, CUSTOMER, ORDER, DISPATCH, RETURN, or SCOPE (a member's access changed).
    entity_type   VARCHAR(16)  NOT NULL,
    entity_id     UUID         NOT NULL,
    godown_id     UUID,
    -- For SCOPE rows: the member whose access changed (also entity_id).
    membership_id UUID,
    -- UPSERT (created or changed), DELETE, or SCOPE.
    op            VARCHAR(8)   NOT NULL,
    txid          XID8         NOT NULL DEFAULT pg_current_xact_id(),
    changed_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ck_sync_change_type CHECK (entity_type IN ('GODOWN', 'PRODUCT', 'CUSTOMER', 'ORDER', 'DISPATCH',
                                                          'RETURN', 'SCOPE')),
    CONSTRAINT ck_sync_change_op CHECK (op IN ('UPSERT', 'DELETE', 'SCOPE')
        AND (entity_type = 'SCOPE') = (op = 'SCOPE')
        AND (entity_type = 'SCOPE') = (membership_id IS NOT NULL))
);

CREATE UNIQUE INDEX uq_sync_change_seq ON sync_change (business_id, seq);
CREATE INDEX ix_sync_change_pending ON sync_change (entity_id) WHERE seq IS NULL;
CREATE INDEX ix_sync_change_age ON sync_change (changed_at);

-- Appends one change, once per transaction for the same record, godown and operation.
CREATE FUNCTION sync_log(p_business UUID, p_type TEXT, p_id UUID, p_godown UUID, p_op TEXT, p_member UUID)
    RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF p_business IS NULL OR p_id IS NULL THEN
        RETURN;
    END IF;
    IF EXISTS (SELECT 1 FROM sync_change
               WHERE seq IS NULL AND entity_id = p_id AND txid = pg_current_xact_id() AND entity_type = p_type
                 AND op = p_op AND godown_id IS NOT DISTINCT FROM p_godown) THEN
        RETURN;
    END IF;
    INSERT INTO sync_change (business_id, entity_type, entity_id, godown_id, membership_id, op)
    VALUES (p_business, p_type, p_id, p_godown, p_member, p_op);
END $$;

-- Row trigger of a synced table. Arguments: entity type; the column holding the entity id (id on
-- the entity's own table, the parent key on a child table); the parent table ('' on the entity's own
-- table); the godown column of the entity ('' when not godown-scoped).
CREATE FUNCTION sync_track() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    v_type      TEXT := TG_ARGV[0];
    v_id_col    TEXT := TG_ARGV[1];
    v_parent    TEXT := TG_ARGV[2];
    v_godown    TEXT := TG_ARGV[3];
    v_row       JSONB;
    v_business  UUID;
    v_id        UUID;
    v_godown_id UUID;
    v_old_godown UUID;
BEGIN
    IF TG_OP = 'DELETE' THEN
        v_row := to_jsonb(OLD);
    ELSE
        v_row := to_jsonb(NEW);
    END IF;
    v_business := (v_row ->> 'business_id')::uuid;
    v_id := (v_row ->> v_id_col)::uuid;
    IF v_parent = '' THEN
        IF v_godown <> '' THEN
            v_godown_id := (v_row ->> v_godown)::uuid;
        END IF;
        IF TG_OP = 'DELETE' THEN
            PERFORM sync_log(v_business, v_type, v_id, v_godown_id, 'DELETE', NULL);
            RETURN NULL;
        END IF;
        PERFORM sync_log(v_business, v_type, v_id, v_godown_id, 'UPSERT', NULL);
        IF TG_OP = 'UPDATE' AND v_godown <> '' THEN
            v_old_godown := (to_jsonb(OLD) ->> v_godown)::uuid;
            IF v_old_godown IS DISTINCT FROM v_godown_id THEN
                PERFORM sync_log(v_business, v_type, v_id, v_old_godown, 'UPSERT', NULL);
            END IF;
        END IF;
    ELSE
        IF v_godown <> '' THEN
            EXECUTE format('SELECT %I FROM %I WHERE id = $1', v_godown, v_parent) INTO v_godown_id USING v_id;
        END IF;
        PERFORM sync_log(v_business, v_type, v_id, v_godown_id, 'UPSERT', NULL);
    END IF;
    RETURN NULL;
END $$;

-- A member's permissions, godown scope or status changed. Argument: the column holding the member.
CREATE FUNCTION sync_scope() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    v_row    JSONB;
    v_member UUID;
BEGIN
    IF TG_OP = 'DELETE' THEN
        v_row := to_jsonb(OLD);
    ELSE
        v_row := to_jsonb(NEW);
    END IF;
    v_member := (v_row ->> TG_ARGV[0])::uuid;
    PERFORM sync_log((v_row ->> 'business_id')::uuid, 'SCOPE', v_member, NULL, 'SCOPE', v_member);
    RETURN NULL;
END $$;

-- Numbers a change at commit from its business's counter (held until the commit ends).
CREATE FUNCTION sync_assign_seq() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    v_seq BIGINT;
BEGIN
    INSERT INTO sync_counter (business_id, last_seq) VALUES (NEW.business_id, 1)
    ON CONFLICT (business_id) DO UPDATE SET last_seq = sync_counter.last_seq + 1
    RETURNING last_seq INTO v_seq;
    UPDATE sync_change SET seq = v_seq WHERE id = NEW.id;
    RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER trg_sync_change_seq AFTER INSERT ON sync_change
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION sync_assign_seq();

CREATE TRIGGER trg_sync_godown AFTER INSERT OR UPDATE OR DELETE ON godown
    FOR EACH ROW EXECUTE FUNCTION sync_track('GODOWN', 'id', '', 'id');
CREATE TRIGGER trg_sync_product AFTER INSERT OR UPDATE OR DELETE ON product
    FOR EACH ROW EXECUTE FUNCTION sync_track('PRODUCT', 'id', '', '');
CREATE TRIGGER trg_sync_product_alias AFTER INSERT OR UPDATE OR DELETE ON product_alias
    FOR EACH ROW EXECUTE FUNCTION sync_track('PRODUCT', 'product_id', 'product', '');
CREATE TRIGGER trg_sync_product_unit AFTER INSERT OR UPDATE OR DELETE ON product_unit_conversion
    FOR EACH ROW EXECUTE FUNCTION sync_track('PRODUCT', 'product_id', 'product', '');
CREATE TRIGGER trg_sync_customer AFTER INSERT OR UPDATE OR DELETE ON customer
    FOR EACH ROW EXECUTE FUNCTION sync_track('CUSTOMER', 'id', '', '');
CREATE TRIGGER trg_sync_customer_alias AFTER INSERT OR UPDATE OR DELETE ON customer_alias
    FOR EACH ROW EXECUTE FUNCTION sync_track('CUSTOMER', 'customer_id', 'customer', '');
CREATE TRIGGER trg_sync_order AFTER INSERT OR UPDATE OR DELETE ON sales_order
    FOR EACH ROW EXECUTE FUNCTION sync_track('ORDER', 'id', '', 'godown_id');
CREATE TRIGGER trg_sync_order_line AFTER INSERT OR UPDATE OR DELETE ON sales_order_line
    FOR EACH ROW EXECUTE FUNCTION sync_track('ORDER', 'order_id', 'sales_order', 'godown_id');
CREATE TRIGGER trg_sync_order_charge AFTER INSERT OR UPDATE OR DELETE ON sales_order_charge
    FOR EACH ROW EXECUTE FUNCTION sync_track('ORDER', 'order_id', 'sales_order', 'godown_id');
CREATE TRIGGER trg_sync_order_cancellation AFTER INSERT OR UPDATE OR DELETE ON sales_order_cancellation
    FOR EACH ROW EXECUTE FUNCTION sync_track('ORDER', 'order_id', 'sales_order', 'godown_id');
CREATE TRIGGER trg_sync_dispatch AFTER INSERT OR UPDATE OR DELETE ON dispatch
    FOR EACH ROW EXECUTE FUNCTION sync_track('DISPATCH', 'id', '', 'godown_id');
CREATE TRIGGER trg_sync_dispatch_line AFTER INSERT OR UPDATE OR DELETE ON dispatch_line
    FOR EACH ROW EXECUTE FUNCTION sync_track('DISPATCH', 'dispatch_id', 'dispatch', 'godown_id');
CREATE TRIGGER trg_sync_dispatch_reversal AFTER INSERT OR UPDATE OR DELETE ON dispatch_reversal
    FOR EACH ROW EXECUTE FUNCTION sync_track('DISPATCH', 'dispatch_id', 'dispatch', 'godown_id');
CREATE TRIGGER trg_sync_return AFTER INSERT OR UPDATE OR DELETE ON sales_return
    FOR EACH ROW EXECUTE FUNCTION sync_track('RETURN', 'id', '', 'godown_id');
CREATE TRIGGER trg_sync_return_line AFTER INSERT OR UPDATE OR DELETE ON sales_return_line
    FOR EACH ROW EXECUTE FUNCTION sync_track('RETURN', 'return_id', 'sales_return', 'godown_id');

CREATE TRIGGER trg_sync_scope_permission AFTER INSERT OR UPDATE OR DELETE ON membership_permission
    FOR EACH ROW EXECUTE FUNCTION sync_scope('membership_id');
CREATE TRIGGER trg_sync_scope_godown AFTER INSERT OR UPDATE OR DELETE ON membership_godown
    FOR EACH ROW EXECUTE FUNCTION sync_scope('membership_id');
CREATE TRIGGER trg_sync_scope_status AFTER UPDATE OF status ON business_membership
    FOR EACH ROW EXECUTE FUNCTION sync_scope('id');
