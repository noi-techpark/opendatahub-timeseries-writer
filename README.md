<!--
SPDX-FileCopyrightText: NOI Techpark <digital@noi.bz.it>

SPDX-License-Identifier: CC0-1.0
-->

# Opendatahub Timeseries Writer

[![REUSE Compliance](https://github.com/noi-techpark/opendatahub-timeseries-writer/actions/workflows/reuse.yml/badge.svg)](https://github.com/noi-techpark/opendatahub-docs/wiki/REUSE)
[![CI](https://github.com/noi-techpark/opendatahub-timeseries-writer/actions/workflows/main.yml/badge.svg)](https://github.com/noi-techpark/opendatahub-timeseries-writer/actions/workflows/main.yml)

Inbound REST API of the [Open Data Hub](http://opendatahub.com/) timeseries platform (formerly "Big Data Platform", BDP).
It accepts JSON DTOs from data collectors, validates them and stores them in a PostgreSQL/PostGIS database.
Read access is provided by the [Timeseries API](https://github.com/noi-techpark/opendatahub-timeseries-api).

Modules:
- `writer`: Spring Boot application (REST API, persistence layer, Flyway migrations).
  Endpoints are in [JsonController.java](writer/src/main/java/com/opendatahub/timeseries/bdp/writer/writer/JsonController.java), described in [openapi3.yml](openapi3.yml)
- `dto`: data transfer objects of the API payloads
- `client`: deprecated Java SDK, kept for reference only. Not part of the build, CI disabled.
  Use the [Go SDK](https://github.com/noi-techpark/opendatahub-go-sdk) and see the [data collection monorepo](https://github.com/noi-techpark/opendatahub-collectors)

## Local setup

Requirements: Java 21, Maven, Docker.

### Docker

```sh
cp .env.example .env
docker-compose up -d
docker-compose logs -f bdp
```

Starts the writer on port `SERVER_PORT` (8999, JDWP debugger on 8990) and Postgres/PostGIS on port 5555
(db/user `bdp`, password `password`, schema `intimev2`).
`docker-compose --profile full up` also starts a local [ninja](https://github.com/noi-techpark/it.bz.opendatahub.api.mobility-ninja) read API on port 8991.

### Native

```sh
docker-compose up -d db        # or use your own PostGIS
cd writer && mvn spring-boot:run
```

The defaults in [application.properties](writer/src/main/resources/application.properties) point to `localhost:5555`.
All settings can be overridden by environment variables (see [.env.example](.env.example)), or by a profile file
`application-<profile>.properties` activated with `SPRING_PROFILE`.

### Database

Schema `intimev2` and all tables are created by Flyway on startup
(`writer/src/main/resources/db/migration`). The database and the user must already exist.
Hibernate does not alter the schema (`spring.jpa.hibernate.ddl-auto=none`).
To migrate manually, set `spring.flyway.enabled=false` and run the SQL files, replacing `${default_schema}` with `intimev2`.

Connection settings: `POSTGRES_SERVER`, `POSTGRES_PORT`, `POSTGRES_DB`, `POSTGRES_SCHEMA`, `POSTGRES_USERNAME`,
`POSTGRES_PASSWORD`, `HIBERNATE_MAX_POOL_SIZE` (HikariCP pool).

### Build and test

```sh
mvn verify
```

Runs the tests (Testcontainers, needs Docker), Spotless, Maven Enforcer and SpotBugs.
Fix formatting with `mvn spotless:apply`. Pre-commit hooks (REUSE, Spotless, Enforcer, SpotBugs):
`pip install pre-commit && pre-commit install`.

## Authentication

Keycloak, OAuth2 bearer tokens (JWT). All `/json/**` endpoints require the role `ROLE_ADMIN` on the
writer client (`KEYCLOAK_CLIENT_ID`), `/actuator/**` is public. See [AUTHZ.md](AUTHZ.md).

```sh
curl -X POST -L "https://auth.opendatahub.testingmachine.eu/auth/realms/noi/protocol/openid-connect/token" \
    --header 'Content-Type: application/x-www-form-urlencoded' \
    --data-urlencode 'grant_type=client_credentials' \
    --data-urlencode 'client_id=odh-mobility-datacollector-development' \
    --data-urlencode 'client_secret=7bd46f8f-c296-416d-a13d-dc81e68d0830'

curl "http://localhost:8999/json/stations" --header 'Authorization: bearer <access_token>'
```

For credentials for a non-development setup write to [help@opendatahub.com](mailto:help@opendatahub.com).

## Data model

JPA entities are in [writer/dal](writer/src/main/java/com/opendatahub/timeseries/bdp/writer/dal)
(Hibernate with Hibernate Spatial/PostGIS, Geotools for coordinate transformation, HikariCP).

| Entity (table)                 | Description |
|--------------------------------|-------------|
| `Station` (`station`)          | Origin of the data: `stationcode`, `stationtype`, `name`, `origin`, point geometry, `active`/`available` flags, optional `parent` station |
| `MetaData` (`metadata`)        | Station metadata as JSON, history of changes per station |
| `DataType` (`type`)            | Type of measured value: unique `cname`, `cunit`, description, `rtype` (e.g. average) |
| `DataTypeMetaData` (`type_metadata`) | Data type metadata as JSON |
| `TimeSeries` (`timeseries`)    | Unique per `station`, `type`, `period` (seconds) and value table (`NUMBER`, `STRING` or `JSON`); references a `partition` |
| `Measurement`, `MeasurementString`, `MeasurementJSON` (`measurement`, `measurementstring`, `measurementjson`) | Latest value of a timeseries (one row per timeseries) |
| `Measurement*History` (`measurement*history`) | All values with `timestamp`, `created_on`, `provenance`. Partitioned by `partition_id` |
| `Provenance` (`provenance`)    | Data collector name and version, and lineage, that wrote a measurement. Allows to trace and clean up data |
| `Partition`, `PartitionDef` (`partition`, `partition_def`) | See [Database partitioning](#database-partitioning) |
| `Edge` (`edge`)                | Line geometry between two stations, modelled as station triple origin/edge/destination. Entity only, no API endpoint writes it |

Example: a station of type `MeteoStation` with code `89935GW` has a timeseries for data type `temperature` (unit °C) with period 300.
Each pushed value updates the latest `measurement` row and appends a `measurementhistory` row.

## DTOs

Defined in [dto](dto/src/main/java/com/opendatahub/timeseries/bdp/dto/dto), used as request/response bodies:

- `StationDto`: station with `id` (station code), `stationType`, `name`, coordinates, `origin`, `parentStation`, `metaData`
- `DataTypeDto`: `name`, `unit`, `description`, `rtype`, `period`, `metaData`
- `SimpleRecordDto`: single value with `timestamp`, `value`, `period`
- `DataMapDto`: tree of records pushed with `pushRecords`: `station code -> data type name -> list of records`, plus the `provenance` uuid
- `ProvenanceDto`: data collector, version and lineage

Main write endpoints (all `POST /json/...`): `provenance`, `syncStations/{stationType}`, `syncStationStates/{stationType}[/{origin}]`,
`syncDataTypes`, `pushRecords/{stationType}`, `reapStations/{stationType}/{origin}/{before}`.
`syncStations` creates and updates stations and, depending on `syncState`/`onlyActivation`, sets the other stations
of that type and origin to inactive.

## Database partitioning

History tables are partitioned by `timeseries.partition_id`. By default only partition 1 exists.
Partitioning is not automated yet, see [sql/partitioning](sql/partitioning).

- **Create a partition**: add a record to the table `partition` and create the matching partition of
  the `measurement*history` tables, using the `partition` id as key, e.g.
  `CREATE TABLE measurementhistory_2 PARTITION OF measurementhistory FOR VALUES IN (2)`
- **Assign timeseries**: rules are declared in `partition_def` and match on `origin`, `stationtype`,
  `type_id` and `period` (`null` is ignored). The partition matching the most fields wins, see
  [PartitionDef.java](writer/src/main/java/com/opendatahub/timeseries/bdp/writer/dal/PartitionDef.java).
  Rules only apply to newly created timeseries.
- **Migrate existing data**: update `partition_id` on the `timeseries` records first, commit, then on the
  `measurement*history` records (batched, this is slow). Keep both in sync, otherwise the outbound API
  can't find the history records.

## Information

- Support: [help@opendatahub.com](mailto:help@opendatahub.com)
- Contributing: [CONTRIBUTING.md](CONTRIBUTING.md)
- Documentation: [docs.opendatahub.com](https://docs.opendatahub.com)
- License: GPL-3.0, see [LICENSE](LICENSE). The project is [REUSE](https://reuse.software) compliant.
