#!/usr/bin/env python3
"""Create G2's two disposable CI databases. Refuses a nonempty/shared PostgreSQL cluster."""
import json
import os
import pathlib
import secrets
import subprocess

if os.environ.get('GITHUB_ACTIONS') != 'true' or os.environ.get('G2_PREPARE_CI_DATABASES') != '1':
    raise SystemExit('Only the explicit isolated GitHub CI job may run this initializer')
if os.environ.get('PGHOST') != '127.0.0.1' or os.environ.get('PGDATABASE') != 'postgres':
    raise SystemExit('CI PostgreSQL must be loopback and start from the postgres maintenance database')

output = pathlib.Path(os.environ['RUNNER_TEMP']) / 'g2-private'
output.mkdir(mode=0o700)


def sql(command, database='postgres'):
    result = subprocess.run(['psql', '-X', '-A', '-t', '-v', 'ON_ERROR_STOP=1', '-d', database],
                            input=command, text=True, capture_output=True, timeout=30, check=True)
    return result.stdout.strip()


if sql("select count(*) from pg_database where not datistemplate and datname<>'postgres'") != '0':
    raise SystemExit('Refusing nonempty PostgreSQL cluster')
if sql("select count(*) from pg_roles where rolname ~ '^(app|migrate)_m[123]$'") != '0':
    raise SystemExit('Refusing existing application roles')

credentials = {}
for module in ('m1', 'm2', 'm3'):
    for prefix in ('APP', 'MIGRATE'):
        name = prefix + '_' + module.upper() + '_PASSWORD'
        credentials[name] = secrets.token_hex(32)
        # GitHub consumes this control command and masks subsequent step environment displays.
        print('::add-mask::' + credentials[name], flush=True)
        sql(f"create role {prefix.lower()}_{module} login password '{credentials[name]}'")

for database in ('pj_g2_repository_ci', 'pj_g2_full_ci'):
    sql('create database ' + database)
    sql('revoke all on database ' + database + ' from public; revoke create on schema public from public;', database)
    for module in ('m1', 'm2', 'm3'):
        sql(f'''grant connect on database {database} to app_{module},migrate_{module};
create schema {module} authorization migrate_{module};
grant usage on schema {module} to app_{module};
alter default privileges for role migrate_{module} in schema {module} grant select,insert,update,delete on tables to app_{module};
alter default privileges for role migrate_{module} in schema {module} grant usage,select on sequences to app_{module};''', database)

path = output / 'postgres-credentials.json'
descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
with os.fdopen(descriptor, 'w') as stream:
    json.dump(credentials, stream)
with open(os.environ['GITHUB_ENV'], 'a') as stream:
    port = os.environ.get('PGPORT', '5432')
    stream.write(f'G2_TEST_DB_URL=jdbc:postgresql://127.0.0.1:{port}/pj_g2_repository_ci?currentSchema=m2\n')
    stream.write(f'G2_TEST_DB_PASSWORD={credentials["APP_M2_PASSWORD"]}\n')
    stream.write(f'G2_TEST_MIGRATION_PASSWORD={credentials["MIGRATE_M2_PASSWORD"]}\n')
    stream.write(f'G2_FULL_TEST_DB_URL=jdbc:postgresql://127.0.0.1:{port}/pj_g2_full_ci\n')
    stream.write(f'G2_FULL_TEST_CREDENTIALS={path}\nG2_FULL_TEST_OUTPUT={output / "acceptance"}\n')
print('Prepared two dedicated G2 databases with separate application and migration roles; no shared data was touched')
