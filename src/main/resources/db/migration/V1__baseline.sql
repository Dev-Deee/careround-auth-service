-- The schema as Hibernate built it before Flyway. Databases from that time are taken over as version 1 without running this.

CREATE TABLE public.auth_user_permissions (
    auth_user_id uuid NOT NULL,
    permission character varying(255),
    CONSTRAINT auth_user_permissions_permission_check CHECK (permission IN ('CREATE_USER', 'DEACTIVATE_USER', 'RESET_PASSWORD', 'ASSIGN_WARD', 'GRANT_PERMISSIONS', 'VIEW_AUDIT_LOGS', 'MANAGE_SYSTEM_CONFIG'))
);

CREATE TABLE public.auth_users (
    id uuid NOT NULL,
    assigned_ward_id uuid,
    created_at timestamp(6) with time zone NOT NULL,
    email character varying(255) NOT NULL,
    grade character varying(255),
    password_hash character varying(255),
    pending_email character varying(255),
    phone_number character varying(255) NOT NULL,
    public_id uuid NOT NULL,
    role character varying(255) NOT NULL,
    status character varying(255) NOT NULL,
    CONSTRAINT auth_users_role_check CHECK (role IN ('DOCTOR', 'NURSE', 'ADMIN')),
    CONSTRAINT auth_users_status_check CHECK (status IN ('PENDING_VERIFICATION', 'ACTIVE', 'INACTIVE', 'SUSPENDED'))
);

CREATE TABLE public.outbox_events (
    id uuid NOT NULL,
    attempts integer NOT NULL,
    created_at timestamp(6) with time zone NOT NULL,
    event_type character varying(255) NOT NULL,
    idempotency_key character varying(255) NOT NULL,
    last_attempt_at timestamp(6) with time zone,
    next_retry_at timestamp(6) with time zone NOT NULL,
    payload text NOT NULL,
    status character varying(255) NOT NULL,
    CONSTRAINT outbox_events_status_check CHECK (status IN ('PENDING', 'SENT', 'DELIVERED', 'FAILED', 'DEAD_LETTER'))
);

CREATE TABLE public.refresh_tokens (
    id uuid NOT NULL,
    expires_at timestamp(6) with time zone NOT NULL,
    issued_at timestamp(6) with time zone NOT NULL,
    revoked boolean NOT NULL,
    revoked_at timestamp(6) with time zone,
    token_hash character varying(255) NOT NULL,
    user_id uuid NOT NULL,
    user_role character varying(255) NOT NULL
);

CREATE TABLE public.verification_tokens (
    id uuid NOT NULL,
    created_at timestamp(6) with time zone NOT NULL,
    expires_at timestamp(6) with time zone NOT NULL,
    purpose character varying(255) NOT NULL,
    token_hash character varying(255) NOT NULL,
    used boolean NOT NULL,
    user_id uuid NOT NULL,
    CONSTRAINT verification_tokens_purpose_check CHECK (purpose IN ('ACCOUNT_ACTIVATION', 'EMAIL_CHANGE'))
);

ALTER TABLE ONLY public.auth_users
    ADD CONSTRAINT auth_users_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.outbox_events
    ADD CONSTRAINT outbox_events_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.refresh_tokens
    ADD CONSTRAINT refresh_tokens_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.auth_users
    ADD CONSTRAINT uk6jqfsuvys3lan090p4mk16a5t UNIQUE (email);

ALTER TABLE ONLY public.verification_tokens
    ADD CONSTRAINT ukclh4tfurdi6ate1t2815l1vn8 UNIQUE (token_hash);

ALTER TABLE ONLY public.auth_user_permissions
    ADD CONSTRAINT ukeodgeochycxj4qx9p3bqvmpg2 UNIQUE (auth_user_id, permission);

ALTER TABLE ONLY public.outbox_events
    ADD CONSTRAINT ukndatjktgs02jyasj8s7onvfsb UNIQUE (idempotency_key);

ALTER TABLE ONLY public.refresh_tokens
    ADD CONSTRAINT uko2mlirhldriil2y7krapq4frt UNIQUE (token_hash);

ALTER TABLE ONLY public.auth_users
    ADD CONSTRAINT ukp2xws6h2o0mmug6xsi9367f80 UNIQUE (public_id);

ALTER TABLE ONLY public.auth_users
    ADD CONSTRAINT ukrplb6qqsauy3r83y0oifj1fuc UNIQUE (phone_number);

ALTER TABLE ONLY public.verification_tokens
    ADD CONSTRAINT verification_tokens_pkey PRIMARY KEY (id);

CREATE INDEX idx_auth_users_email ON public.auth_users USING btree (email);

CREATE INDEX idx_auth_users_phone ON public.auth_users USING btree (phone_number);

CREATE INDEX idx_outbox_status_retry ON public.outbox_events USING btree (status, next_retry_at);

ALTER TABLE ONLY public.auth_user_permissions
    ADD CONSTRAINT fkni7s12nnl7n1cnwq76tm20m0q FOREIGN KEY (auth_user_id) REFERENCES public.auth_users(id);

