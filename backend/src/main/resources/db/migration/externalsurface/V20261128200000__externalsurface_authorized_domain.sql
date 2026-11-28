-- ADR 0009: the domain the Designated Officer authorized, stored at activation. The profile's domain may change
-- later (organization:edit includes the consultant); checks pause until the officer authorizes the new one.
alter table externalsurface.surface add column authorized_domain text;
-- Surfaces activated before this column: the domain of their last check is the best record of what was authorized.
update externalsurface.surface set authorized_domain = collecting_domain where active;
alter table externalsurface.surface add constraint surface_active_has_domain
    check (not active or authorized_domain is not null);
