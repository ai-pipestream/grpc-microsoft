# AGENTS.md: grpc-microsoft

Read the workspace guide first:
[grpc-integration/AGENTS.md](https://github.com/ai-pipestream/grpc-integration/blob/main/AGENTS.md).
It has the repository map, where the open work lives, the standing rules,
the testing model and what to focus a review on. This file adds what is
specific to the Microsoft (SharePoint Online, OneDrive, Entra) connector.

## Which branch this describes

`main`: the reads, the write rpcs, the Entra and SharePoint security reads,
term columns, the admin service and the change stream
(`MicrosoftChangeService`).

## Build

Check out [grpc-integration](https://github.com/ai-pipestream/grpc-integration)
next to this repository (same branch name when it exists), then:

```
./gradlew build      # unit, fake-server and replay tests; javadoc; never calls Microsoft
buf lint             # STANDARD + COMMENTS on grpc-microsoft-api, buf 1.76.0
```

Java 25. Any compiler, javadoc or Gradle deprecation warning fails the
build. Do not change how tests are run.

## Modules

| Module | What |
|---|---|
| `grpc-microsoft-api` | `ai.pipestream.microsoft.v1`. `microsoft_service.proto` is the service; `drive.proto`, `list.proto`, `site.proto`, `permission.proto`, `write.proto`, `directory.proto` (Entra), `site_security.proto` (SharePoint groups, role assignments, `SiteAcl`, `SiteAdmins`), `site_change.proto` (the SharePoint change log), `term_store.proto`, `microsoft_admin_service.proto`, `change_feed.proto` (`MicrosoftChangeService`), `rpc_role.proto` (the `rpc_role` option every rpc of `MicrosoftService` carries: read, generic or write) and `connector.proto` (the settings, secrets and options of the connector platform's `ConnectorService`). |
| `grpc-microsoft-service` | The process (port 9096). `MicrosoftGrpcService` (rpc handlers), `GraphClient`, `GraphAuth` and `ClientCertificate` (secret or certificate sign-in), `MicrosoftSessions` (the process connection), `MicrosoftMapper`, `MicrosoftCrawler` (one delta-driven pass, site by site), `ItemSweep` with `DriveItems` and `ListItems` (one drive or list of it), `PermissionMoves` (what a site's change log says of role assignments and moved items), `ListSecurity` (which role assignments apply to each item of a list), `PageReads` and `ReadFailures` (concurrent reads and which failure ends a pass), `WritePlans`, `UploadHandler`, `MutateHandler` (`$batch`), `ListFieldWriter` and `ColumnSpecs` (typed column values), `SharePointRest`, `SiteSecurityReader` with `GroupOwners` (the owners behind a claim), `FollowedAccess` (whose readers changed), `SiteSecurityWriter`, `SiteSecurityMapper` and `SiteChanges` (`getchanges`), `DirectoryWriter` (Entra group writes), `PermissionWriter` (sharing links, invitations, permission changes). Change stream: `MicrosoftChangeGrpcService`, `GraphSubscriptions`, `SubscriptionRenewer`, `NotificationReceiver`, `NotificationBus`. Connector platform: `MicrosoftConnectorGrpcService` (`ai.pipestream.integration.v1.ConnectorService`: Describe, Probe, Discover, Extract, Fetch, Write, WatchChanges and InvokeAction), `MicrosoftExtract` (one Extract pass over the crawler), `DirectoryPass` (Entra users, groups and group members of a pass whose kinds name them, from the connection-wide cursor), `DirectorySweep` (one such kind by Graph delta: deletes only what the delta marks removed, reads again what Entra does not serve yet) and `GroupMembers` (the members of each group the delta names, listed in full), `MicrosoftWatch` (the passes of one `WatchChanges` call, the next one started early by a change notification for its tenant; the stream is grpc-integration's `WatchStream`), `MicrosoftFetch` (one entity by its native id) and `MicrosoftAccessFetch` (a permission, `site_acl`, `site_group`, `site_admins` or a `group_member` of an Entra group, and with `include_security` which `site_acl` applies to a drive, list or item; the SharePoint kinds and `include_security` need the certificate), `MicrosoftWrite` (one write of drive items and list items; its frames run in grpc-integration's `WriteStream`) and `ContentUpload` (the bytes of a write), `MicrosoftActions` (the custom actions: every rpc of `MicrosoftService` whose `rpc_role` is `RPC_KIND_READ` or `RPC_KIND_WRITE`; a write rpc names the entities it wrote in the write table, for its receipts; the action runs the rpc's own handler, whose failure reaches it through `MicrosoftGrpcService.FAILURE_TAP`; `MicrosoftAccessActions` holds the rows of the permission, role, site group and Entra group rpcs), `MicrosoftKinds` (one kind per `MicrosoftEntity` variant), `MicrosoftEntities` (envelopes), `ConnectorErrors`. |
| `grpc-microsoft-admin` | `MicrosoftAdminService`: list, ensure (with `dry_run`) and revoke per-site application grants. The only process that signs in with `Sites.FullControl.All`; deployed on its own. Default port 9097, the same as the sync ledger's default. |
| `grpc-microsoft-connector` | Microsoft Copilot / Graph Connector Agent adapter (port 30303): `ConnectorCrawlerServiceImpl` (a crawl is an Extract run of the core), `CrawlItemMapper`, `FileContent`, `AccessLists` (who may read each item). Its `Contracts/` protos are a frozen MIT copy of Microsoft's wire and are outside the Buf workspace. |
| `grpc-microsoft-output` | Store keys, OKF catalog mapping, the `microsoft-connector` output format; `src/main/okf/microsoft.okf.txtpb`, the OKF sink's CEL rules. |
| `grpc-microsoft-mcp` | `microsoft_*` tools for the combined MCP server. |

## Contract references

- `docs/contracts/microsoft-gap-analysis.md`: entities and rpcs against
  Graph v1.0, design decisions, what is left out and why.
- Graph first. SharePoint REST is used only where Graph has no route or
  refuses the operation: site groups and members, role assignments and
  inheritance, site admins, the change log (`getchanges`), hyperlink and term column creation
  (`CreateFieldAsXml`), hyperlink values (`ValidateUpdateListItem`).
  SharePoint REST app-only calls need the certificate credential.
- `docs/permissions.md` lists which permission and site grant each rpc
  needs and whether that is proven on the test tenant. A pull request that
  adds an rpc or changes what an identity must hold updates it
  (`PermissionsDocTest`).

## Tests

| Suite | Live task (opt-in) | Replay in `test` | Recordings |
|---|---|---|---|
| `WriteScenarios` (writes and security reads) | `liveWriteTest` (`MICROSOFT_LIVE_WRITE=1`, `MICROSOFT_SITE_ID`) | `MicrosoftWriteReplayTest` | `grpc-microsoft-service/.../recordings/microsoft/` |
| `ChangeScenarios` (change stream, subscription renewal, Entra users and groups) | `liveChangesTest` | `MicrosoftChangeReplayTest` | `.../recordings/microsoft-changes/` |
| `AdminGrantScenarios` | `:grpc-microsoft-admin:liveAdminTest` (grant changes only with `MICROSOFT_ADMIN_LIVE_CHANGE=1`) | `MicrosoftAdminReplayTest` | `grpc-microsoft-admin/.../recordings/admin/` |
| read coverage | `liveCoverageTest` | none | report only |
| `ConnectorService.Write` and `InvokeAction` (`MicrosoftConnectorWriteIT`: a new folder and file it deletes, one item of the coverage list it deletes, a folder made, renamed and deleted through actions) | `liveWriteTest` | `MicrosoftWriteTest`, `MicrosoftActionTest` (fake server, not a replay) | none |
| Access control through `ConnectorService` (`MicrosoftConnectorAccessIT`, certificate: Fetch of the site's `site_acl`, `site_admins` and one `site_group`; a new folder read with `include_security` before and after an organization link made through `create_sharing_link`, the link removed through `delete_permission`, the folder deleted) | `liveWriteTest` | `MicrosoftAccessFetchTest`, `MicrosoftAccessActionTest` (fake server) | none |
| Extract passes recorded by the real core (`MicrosoftLivePassIT`: two full passes over the site around a new file, then a rename and a delete from the cursors; directory passes around a new Entra group, a member added and removed, and the group's delete) | `liveWriteTest` | `MicrosoftCorePassTest`, `MicrosoftDirectoryPassTest` (fake server) | none |
| Who may read, up to Microsoft's crawl contract (`MicrosoftCopilotAccessIT`, certificate: crawls through the Copilot adapter, the core and the connector around a new file with role assignments of its own, while an Entra group and its owners join and leave a new SharePoint group that may read it, and around a folder moved into and out of one such a group may read; the folders and the groups deleted) | `liveWriteTest` | `MicrosoftCopilotAccessTest` (the recorded security passes), `MicrosoftFollowedAccessTest` | none |
| The release images of the core, the OKF sink and this connector in the core's compose stack (`MicrosoftLiveStackIT`: a full pass with security, every row delivered, the bundle's file bytes compared with Graph's; then a pass from the cursors and a second full pass that deliver nothing; then a full crawl of the site through the Copilot adapter with its secret, every item with its readers, an incremental one, and its refusals without) | `scripts/live-stack.sh`, which runs `liveStackTest`; reads the tenant only | `MicrosoftCorePassTest`, `MicrosoftOkfSinkTest` (one process each) | none |
| A full pass through the same stack that breaks twice inside the document library (`MicrosoftLiveSweepIT`: the core killed, whose run goes on, then the connector, and a new run; the library read on from the delta page it had reached, no row deleted, and a frozen hook on every drive item that holds back nothing) | `scripts/live-stack.sh --sweep`, which runs `liveStackSweepTest`; reads the tenant only | `MicrosoftCorePassTest` (fake server) | none |
| A watch run with `full_pass_interval` through the same stack (`MicrosoftLiveWatchIT`, certificate: every scope dated by the first pass, passes within the interval that reconcile nothing, and the `site_acl` row of a new file, deleted after the first pass, gone with the next full sweep; the file's folder deleted) | `scripts/live-stack.sh` with `MICROSOFT_LIVE_WRITE=1` | `MicrosoftFullSweepTest` (the same steps, `FullSweepWatch`, on the recorded security passes) | none |
| Scale through the same stack (`MicrosoftLiveScaleIT`: the library seeded with `SCALE_FILES` files under `pipestream-scale/` (default 2000; `ScaleFiles`, left on the site), then a full pass, a pass from the cursors and a pass after 10 files change (given their seeded bytes again after), timed, with the containers' CPU and memory and the stores' sizes) | `scripts/live-stack.sh --scale`, which runs `liveStackScaleTest`; writes | none | none |
| smoke | `liveSmokeTest` | none | none |
| the files the scale runs left (`ScaleFiles`) | `liveScaleCleanup` (`MICROSOFT_LIVE_SCALE_CLEANUP=count`, or `delete`) | `ScaleFilesTest` | report only |
| stale sharing link groups (`StaleLinkGroups`) | `liveLinkGroupCleanup` (`MICROSOFT_LIVE_LINK_GROUPS=list`, or `delete`) | `StaleLinkGroupsTest` (the rule only) | report only |

Recording and scrubbing rules:
`grpc-microsoft-service/src/test/resources/recordings/README.md`.
`RecordingScrubber` and the replay transports are in the service module's
`testFixtures` so the admin module shares them. `RecordingsHygieneTest`
checks every committed file in every build, including percent-encoded
email addresses.

The write replay can save the records its security and directory reads
answered (a security crawl pass, `ListUsers`, a full `DeltaGroups`,
one group with its owners) as length-delimited protobuf, one file per kind.
protomolt's ACL mapping tests use those files:

```
./gradlew :grpc-microsoft-service:test --tests '*MicrosoftWriteReplayTest' -PreplayRecordsDir=/absolute/dir
```

Live runs go through `.github/workflows/ci.yml` `workflow_dispatch` inputs
(`run_live_write`, `run_live_stack`, `run_live_stack_scale` with `live_stack_scale_files`, `run_live_coverage`, `run_live_admin`,
`import_recordings_run_id`, `import_admin_recordings_run_id`,
`run_live_changes`, `run_live_fixture`, `run_live_grant_probe`,
`run_live_link_groups`, `live_scale_cleanup`). Seeded files make every full
pass of the test site slower, so set `live_scale_cleanup` to `count`, then
`delete`, when the scale work is done; `run_live_stack_sweep` needs more than
400 of them, which `run_live_stack_scale` uploads. Some inputs change tenant grants, and
`live_link_groups_delete` deletes site groups.
`run_live_fixture` leaves `pipestream-coverage-sample.txt` and one item in
the list `pipestream-coverage` on the test site; the read-only coverage run
reads them, so do not delete them. `run_live_grant_probe` tries the writes
that need no new list next to that fixture and prints whether each was
allowed; with `run_live_admin` and `live_admin_set_role` it shows what a
lower site grant permits.
Reviewers do not dispatch them.

## Microsoft specifics to keep in mind

- Live behaviour found so far (each has a test or a mapping): Graph answers
  411 to a POST with no body, so bodyless actions send `{}`; Graph refuses
  hyperlink and term column creation and hyperlink value writes; SharePoint
  drives silently drop `driveItem.description`; Graph's term store does not
  serve application tokens, so term store reads are unproven; group members
  and role assignments need the site grant `fullcontrol`, not `manage`;
  upload sessions are called without `Authorization`; the SharePoint
  change log shows an inheritance break as `SCOPE_ADD` and a reset as
  `SCOPE_DELETE` on the item, and accepts a token older than the log;
  group and group member changes are only in the site collection log and
  name the group, not the member; Graph asks for a reauthorization of a
  50 minute drive subscription about 16 minutes before it expires; for
  some seconds after `CreateGroup`, Entra answers 404 to reads and writes of
  the new group, also after one read has already found it, and a new member
  is missing from the group's member list; so a 404 is never a delete in a
  directory pass; Graph answers 501
  to `grant` on an item's permission route and takes it on `/shares`; a
  sharing link's hidden group carries the link's Graph permission id; a
  directory group invited to a file gets Limited Access on the site; removing
  a link's permission removes its group at once, and deleting a shared file
  without removing its link first leaves the link's group on the site, so
  live steps remove their links before the file; since December 2026 Graph
  lists a link of scope `existingAccess` on every drive item, shared or not
  (an uploaded file it was never shared from lists one), and its delete
  answers success and leaves it listed.
- Updates and deletes send `expected_etag` as If-Match; 412 maps to
  `ABORTED`. 429 and 503 map to `RESOURCE_EXHAUSTED` / `UNAVAILABLE` with
  `RetryInfo`.
- The gRPC message size is one setting per process, `GRPC_MAX_MESSAGE_BYTES`
  (unset = the largest message gRPC carries). Servers and channels are built
  through grpc-integration's `GrpcTransport`; one built any other way has
  gRPC's 4 MiB default, no TLS and no check of its callers, and is a finding.
  The one exception is the port `ConnectorServer` opens to the Graph Connector
  Agent, which runs on the same computer and speaks no TLS: it is plaintext,
  takes the transport's message limit and listens on the loopback address
  unless `CONNECTOR_GRPC_HOST` names another. `AgentCheck` refuses every
  request there that does not carry one of `CONNECTOR_AGENT_SECRETS` as its
  Basic password, except those of the health service and
  `ConnectorInfoService`. The core and the connections it crawls come from the
  environment (`AdapterSettings`); a request that could name another core or
  connection is a finding, and so is reflection on that port.
- TLS and authenticated callers are the default. No code or image chooses
  `GRPC_SECURITY=plaintext` for the user; tests name it
  (`TestTransport.PLAINTEXT`, `FakeIntegrationCore.PLAINTEXT`). The
  notification receiver takes its certificate from
  `GrpcTransport.httpsContext()`, and Graph's calls are checked by their
  `clientState`.
- A revision id is `etag#digest` (`MicrosoftRevisions`), and `If-Match` gets
  the eTag part. Graph changes a folder's size and child count, and a list's
  last-modified time, under one eTag, and the core refuses one revision with
  two payloads (`REVISION_CONFLICT`). What differs between two reads of one
  state of a drive item stays out of the payload: the download URL, and the
  application ids and folder name that an item read returns and a delta does
  not. A pass whose options add to a kind's payload sends that kind
  `partial`.
- An Extract pass with `include_security` re-reads security in full each pass. A
  resumed pass reads the site's change log from the token each drive and list
  keeps in its own cursor (`CrawlCursor.security_change_tokens`) and emits
  again the items at and below a `SCOPE_ADD`, `SCOPE_DELETE`, `RENAME` or
  `MOVE_INTO` (`PermissionMoves`): Graph's delta names a moved folder and
  nothing in it, and SharePoint has no other role assignments for what moved
  than those of its new place. A cursor older than the log's retention can miss
  one, and a full pass heals it. An item below such a change that cannot be read fails its drive or list.
  A drive or list whose cursor has no token, since its last sweep read no
  security, is swept in full. So is one whose security SharePoint refused at
  the last sweep and gives now, or the other way round
  (`CrawlCursor.refused_security`): each of its items names another record.
- Security is read before the items, so a pass can meet an item that was made
  in between. `ListSecurity.owner` asks SharePoint for that one item; it never
  takes the list's role assignments for an item it has not seen.
- With `ExtractOptions.follow_access` a pass also emits the items whose readers
  may have changed (`FollowedAccess`): it compares digests of the role
  assignments that let someone read, of the groups they name and of the
  administrators with those in the drive's or list's cursor
  (`CrawlCursor.item_readers`). When what most items inherit changed, the drive
  or list is swept in full, after the deletes since its link were read. The
  Copilot adapter asks for it, because its agent keeps the readers on the item;
  a sink with `resolve_access` does not need it.
- Every item the Copilot adapter sends has an access list (`AccessLists`), and
  one that denies everyone when its role assignments were not read. Nothing
  widens a list: what was not read, an organization or anyone link and a claim
  without an Entra object id grant nothing.
- A scope's cursor is sent on its marker as soon as the scope is done, and the
  core stores it there, so a pass that ends early is resumed after the drives
  and lists it finished. A cursor therefore holds everything its scope resumes
  from and never relies on the cursor of another scope. `PassCompleted.cursors`
  holds only the empty cursors of scopes the next pass starts over.
- A full sweep of a drive or list sends a `ScopeProgress` after every page but
  the last (`ItemSweep.Progress`). Its cursor is a `CrawlCursor` with one entry
  in `sweeps`: the next page and what the sweep knew when it began (its start,
  the change token, who could read). What a sweep needs at its end and cannot
  read again belongs in `SweepProgress`.
- What a pass cannot read is an `EntityError` and the pass goes on.
  `ReadFailures.endsPass` names the failures that end it: what every other read
  would meet too. An unread item stays in the cursor
  (`CrawlCursor.unread_drive_items`, `unread_list_items`) until a pass reads it
  or Graph answers 404; an unread site, drive or list gets no marker and no
  cursor. A new read in a sweep goes through `ItemSweep`, not around it.
- `GraphClient` sends a failed read again, never a write. A read that is a
  `POST` (SharePoint's `getchanges`) goes through `GraphClient.read`.
- A recorded run and its replay send one request at a time
  (`Recordings.IN_ORDER`, `ReplayTransport.LIMITS`); `RecordedGraph` serves
  recorded answers in any order and replaces chosen ones.

## Review hot spots

- `MicrosoftCrawler` / `MicrosoftExtract`: scoped passes marked as full
  sweeps, 410 on one drive's delta link, a pass without lists or security
  marking those scopes complete (issues #10, #14, #23): a scope marked
  complete lets the core reconcile everything under it as deleted.
- `GraphPager`: silent fallback to Graph's default projection on 400 (#16).
- `grpc-microsoft-connector`: dropped content and mismatched delete ids
  (#12, #13).
- `SiteSecurityReader` / `SiteSecurityMapper`: Limited Access, sharing
  links, completeness when a read is refused (#3).
- `UploadHandler` resume tokens (HMAC-signed) and `MutateHandler` batching.
- `RecordingScrubber`: anything that could leak tenant data.
