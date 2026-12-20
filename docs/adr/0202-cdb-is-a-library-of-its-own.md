# 202. cdb is a library of its own

| Date | Status | Decided by |
|---|---|---|
| 2026-12-11 | accepted; built; supersedes the "where" row of [record 158](0158-cdb-comandos-own-database.md); its "launch" row amended by [record 203](0203-a-comando-restart-moves-the-server-to-its-cdb.md) | Miguel and Claude |

## 1. Context

cdb was a module of this repository, package `dev.marregui.comando.cdb`, with "no public interface other than comando"
(record 158). Since 2026-11-23 it changed in two commits; 30 of its 43 commits since 2026-11-11 touched only cdb and
its docs. Its store format refuses an unknown version in both the write-ahead log and the table metadata, so an older
engine fails safely on a newer store. Miguel, 2026-12-11: extract it into its own public repository.

## 2. Decision

| Question | Rule | Why |
|---|---|---|
| where | `marregui/cdb`, public, Apache 2.0, history kept; package `dev.marregui.cdb` | a library others can use; renamed now, while comando is its only user |
| distribution | a tag `v<version>` releases `cdb-<version>.jar` and its `SHA256SUMS` as assets; comando reads the jar through an `ivy` repository on the release download URL, pinned in `libs.versions.toml` | a public release asset downloads without a token; GitHub Packages' Maven registry asks for one even for a public package |
| version | the release version is in the jar's manifest and in `SELECT version()` (`PostgreSQL 12.3, compiled by cdb <version>, 64-bit`) | the machine's server outlives the desktop: which release runs is read, not guessed |
| boundaries | cdb's `CdbArchitectureTest` keeps the page-borrowing rule; comando's `db` keeps the facade-only rule (`CdbFacadeRulesTest`) | each repository checks what it owns |
| launch | `MachineCdb` starts `dev.marregui.cdb.CdbServe` from the copied jar; the machine folder, ports, registry and data are unchanged | a cutover that is a restart |

## 3. Consequences

- A change to cdb that comando needs is a cdb release and a version bump here.
- cdb's guide, SQL reference, module page and their pictures live only in `marregui/cdb`; this repository's docs link
  there. Records 158–188 stay here as comando's decisions and are copied there.
- `ThreadRulesTest` and `FileReadRulesTest` no longer exempt cdb's classes: comando's main classes no longer include
  them.
