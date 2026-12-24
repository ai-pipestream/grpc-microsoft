# grpc-microsoft

Microsoft Graph as typed gRPC. The proxy speaks Graph REST upstream and
gRPC downstream for SharePoint sites, drives, files, lists, security and
Entra groups. It serves the connector platform's `ConnectorService`
(delta-driven Extract passes, Fetch, Write, WatchChanges and actions),
streams Graph change notifications, ships the OKF sink's rule file, MCP
tools, and a Microsoft Copilot (Graph Connector Agent) connector process.

The shared, source-neutral pieces (the connector platform core: catalog,
ledger, entity runs, sinks including the OKF sink, the combined MCP
server) live in
[grpc-integration](https://github.com/ai-pipestream/grpc-integration).
This repo was split out of
[grpc-confluence](https://github.com/ai-pipestream/grpc-confluence) with
its history.

This repository is licensed under Apache-2.0. The third-party Microsoft
contracts retain their MIT license and notices.

The Microsoft Copilot connector wire contracts are copied from
[Custom-Copilot-Connector-using-Connector-SDK](https://github.com/microsoft/Custom-Copilot-Connector-using-Connector-SDK)
(MIT). See `grpc-microsoft-connector/NOTICE`.

## Modules

Group `ai.pipestream.microsoft`, version `0.1.0-SNAPSHOT`.

| Module | Port | What it is |
|---|---|---|
| `grpc-microsoft-api` | | The API proto contract (`ai.pipestream.microsoft.v1`). 1:1 Microsoft Graph surface we crawl, validated for gRPC. |
| `grpc-microsoft-service` | 9096 | Live Graph proxy for sites, drives, and files. |
| `grpc-microsoft-output` | | The OKF sink's rule file `src/main/okf/microsoft.okf.txtpb` (CEL rules over `integration.v1` entities; a file's rules read its bytes as `content`), checked against the goldens under `src/test/resources/okf-golden` by `MicrosoftOkfRulesTest`. `./gradlew :grpc-microsoft-output:okfPlugin` writes it with its descriptor set to `build/okf/` for the sink's `SINK_PLUGIN_DIR` and compiles the rules; `check` runs it. |
| `grpc-microsoft-connector` | 30303 | Microsoft Copilot / GCA adapter: each crawl is an Extract run of a catalog connection through the connector platform core. |
| `grpc-microsoft-mcp` | | `microsoft_*` tools for the combined `grpc-mcp` server (`McpToolProvider`). `run` starts that server with these tools. |
| `grpc-microsoft-admin` | 9097 | `MicrosoftAdminService`: lists, ensures and revokes the per-site grants of applications that hold `Sites.Selected`. The only part that runs with `Sites.FullControl.All`; deployed on its own. |

## Building

The core modules are Maven dependencies
(`ai.pipestream.integration:grpc-integration-api:0.1.0-SNAPSHOT` and friends).
There are two ways to get them:

1. **Sibling checkout (recommended).** Clone grpc-integration next to
   this repo. `settings.gradle.kts` sees `../grpc-integration` and
   includes it as a Gradle composite build, so the core builds from source
   and no registry access is needed:

   ```
   git clone https://github.com/ai-pipestream/grpc-integration
   git clone https://github.com/ai-pipestream/grpc-microsoft
   cd grpc-microsoft
   ./gradlew build
   ```

   A checkout elsewhere: `./gradlew build -PintegrationDir=/path/to/grpc-integration`.

2. **Published snapshots.** Without a checkout the snapshots resolve from
   the ai.pipestream Forgejo registry
   (`https://git.rokkon.com/api/packages/ai-pipestream/maven`, no
   credentials needed to read).

CI checks out both repositories side by side and uses option 1.

## Microsoft Graph proxy

```
MICROSOFT_TENANT_ID=...
MICROSOFT_CLIENT_ID=...
MICROSOFT_CLIENT_SECRET=...
MICROSOFT_SITE_ID=...               # optional; empty = signed-in user's drive
MICROSOFT_DRIVE_IDS=...             # optional comma-separated allowlist
MICROSOFT_GRPC_PORT=9096
MICROSOFT_UPLOAD_MAX_SPOOL_BYTES=0  # optional; most bytes one UploadItem without a size may spool, 0 = no limit
MICROSOFT_MAX_CONCURRENT_UPLOADS=16 # optional; most UploadItem calls in progress at once, 0 = no limit
MICROSOFT_MAX_IN_FLIGHT=8           # optional; most requests in flight per connection
MICROSOFT_MAX_THROTTLE_WAIT_SECONDS=300  # optional; longest wait of one request on 429 / 503
MICROSOFT_READ_RETRIES=4            # optional; how often a failed read is sent again
MICROSOFT_READ_BACKOFF_MILLIS=500   # optional; wait before the first of them, doubling after that
GRPC_MAX_MESSAGE_BYTES=2147483647   # optional; the largest gRPC message accepted
GRPC_TLS_CERT_FILE=tls/connector.pem     # required, with the key (see Transport security)
GRPC_TLS_KEY_FILE=tls/connector.key
GRPC_AUTH_TOKENS=<token>,<token>         # required; the callers: the core, the MCP server
```

On one machine, `GRPC_SECURITY=plaintext` takes the place of the certificate
and the tokens.

```
./gradlew :grpc-microsoft-service:run
```

RPCs: `GetMe`, `ListSites`, `ListDrives`, `ListChildren` (stream), `GetItem`
and the rest of `microsoft_service.proto`. A crawl is a
`ConnectorService.Extract` pass (see [Connector platform](#connector-platform)).
Handlers run on virtual threads.

Each connection (the environment's, and every saved connection the
`ConnectorService` is given) has at most `MICROSOFT_MAX_IN_FLIGHT`
requests in flight at a time (default 8). Graph requests, SharePoint REST
requests, upload chunks and download redirects of the connection count
together, and callers take their turn in arrival order. A request holds its slot until the response headers have
arrived, not while a download is read. The server does not start when the
variable is set to anything but a whole number of at least 1. Every crawl
pass logs one line at INFO with the requests the connection sent while it
ran, the most that were in flight at once, the 429 and 503 answers and the
time callers waited.

A 429 or 503 answer pauses every request of the connection, Graph and
SharePoint REST alike, until the time its `Retry-After` names has passed
(a number of seconds or an HTTP date). An answer that names no time ahead
pauses them for 2 seconds, and for twice as long each time the same request
is answered that way again. The throttled request is then sent again, so a
crawl pass waits through a throttled period instead of failing.
`MICROSOFT_MAX_THROTTLE_WAIT_SECONDS` (default 300) is the longest one
request waits this way in total, and the longest pause one answer sets:
when a request has waited that long it is sent once more, and if that
answer is a 429 or 503 too the rpc fails with `RESOURCE_EXHAUSTED` or
`UNAVAILABLE` and `RetryInfo`. 0 means never wait: the first such answer
fails the rpc. The server does not start when the variable is not a whole
number of at least 0.

A read that is answered 500, 502 or 504, or whose connection fails, is sent
again up to `MICROSOFT_READ_RETRIES` times (default 4; 0 = never). The first
wait is `MICROSOFT_READ_BACKOFF_MILLIS` (default 500) and each further one
twice as long, with up to half of it added at random, or the answer's
`Retry-After` when that is longer. Only the failed read waits, and a write is
never sent again. The server does not start when either variable is not a
whole number of at least 0.

`GRPC_MAX_MESSAGE_BYTES` is the largest gRPC message the proxy, the admin
service and the Copilot connector accept, on their servers and on the channel
to the core; unset it is 2147483647, the largest gRPC carries. A process does
not start when it is not a whole number from 1 to that. An entity larger than
the smaller of the proxy's limit and the one its caller sends (header
`pipestream-max-message-bytes`) is an `EntityError` with reason
`ENTITY_TOO_LARGE` in an Extract or watch pass, and the pass goes on. See
[Message size](https://github.com/ai-pipestream/grpc-integration#message-size)
in grpc-integration.

### Transport security

The core sends the proxy the secrets of its connections, so the proxy, the
admin service and the MCP server use TLS and check who calls them unless
`GRPC_SECURITY=plaintext` says otherwise. They read the settings of
[Transport security](https://github.com/ai-pipestream/grpc-integration#transport-security)
in grpc-integration: `GRPC_TLS_CERT_FILE`, `GRPC_TLS_KEY_FILE`,
`GRPC_TLS_TRUST_FILE`, `GRPC_TLS_CLIENT_AUTH`, `GRPC_AUTH_TOKENS` and
`GRPC_CALL_TOKEN`. A server does not start without a certificate, nor without
accepted tokens or `GRPC_TLS_CLIENT_AUTH=require`. A call without an accepted
token ends with `UNAUTHENTICATED` before its handler runs; only the health
service answers without one. The notification receiver serves HTTPS with the
same certificate, and plain HTTP under `GRPC_SECURITY=plaintext`.

Write RPCs (need a `Sites.Selected` site grant of `write` or higher, see
[Permissions](#permissions)): `UploadItem` (bidi stream; upload sessions
for large files, resumable), `CreateFolder`, `UpdateDriveItem`,
`DeleteDriveItem`, `RestoreDriveItemVersion`, `CopyDriveItem` (stream),
`CreateListItem`, `UpdateListItemFields`, `DeleteListItem`,
`EnsureColumns`, `EnsureList`, and `Mutate` (bidi stream; packs writes
into Graph `$batch` requests). Updates and deletes take `expected_etag`
(sent as `If-Match`); a mismatch is `ABORTED`.

An `UploadItem` whose header declares `size` is sent to Graph as it
arrives. Without `size` the server keeps the content in a file in its
temporary directory (`java.io.tmpdir`) until the end frame, and deletes
the file when the call ends, however it ends.
`MICROSOFT_UPLOAD_MAX_SPOOL_BYTES` is the most bytes one such upload may
spool (a whole number of bytes; 0, the default, is no limit; the server
does not start on any other value). An upload that passes it, or whose
chunk the spool volume has no space for, is refused with
`RESOURCE_EXHAUSTED` while it is being received. Uploads that declare
`size` are not spooled and not limited by it.

Each `UploadItem` in progress holds its content (a small file) or one
fragment (a large file) in memory. `MICROSOFT_MAX_CONCURRENT_UPLOADS`
(default 16, 0 = no limit) is the most calls the server runs at once; a call
over it is refused with `RESOURCE_EXHAUSTED` at its header, before any
content is held. A slot is given back however the call ends.

An Extract pass with `include_security` also reads SharePoint's own security: each
site's groups with their members (`site_group`), the role assignments of the
site and of every list and item that has its own (`site_acl`), and on every
drive, list and item the id of the `site_acl` that applies to it
(`acl_owner_id`). A pass resumed from a cursor also reads the site's change
log from where each drive and list last read it: a list item that stopped inheriting, or inherits again, is emitted
again with everything below it even when no delta reports it, and role
assignments that are gone are emitted as deletes. A claim that stands for the
owners of an Entra group carries them (`group_owners`), read from Entra. With
the option `follow_access` such a pass also emits each item whose readers may
have changed though the item did not: a caller that keeps the readers with the
item, as the [Copilot connector](#who-may-read-an-item) does, needs no other
way to follow them. `SetSiteRoleInheritance` makes a list or list item stop
inheriting, or inherit again. `CreateSiteGroup` and `DeleteSiteGroup`,
`AddSiteGroupMember` and `RemoveSiteGroupMember` change SharePoint groups;
`AddSiteRoleAssignment` and `RemoveSiteRoleAssignment` grant or take one
permission level (`ListSiteRoleDefinitions` lists them) on a site, list or
list item that has its own role assignments. These writes need the
certificate credential and the site grant `fullcontrol`.

`CreateSharingLink` makes a sharing link on a drive item or list item (for
the organization, for anyone, or for named people) and `InviteRecipients`
grants people or groups access to a drive item; neither sends mail unless
asked. `GrantLinkAccess` and `RevokeLinkAccess` add people to and take them
off a link; with the site grant `write`, `GrantLinkAccess` needs the
`share_id` that `CreateSharingLink` answered, because Graph does not return
it again. `GetPermission` reads one permission, `UpdatePermission` changes
its roles or expiry and `DeletePermission` removes it. SharePoint keeps one
hidden group for each link; `SiteGroup.sharing_link` and
`SitePrincipal.sharing_link` say which item, kind of link and scope such a
group stands for, so a reader of role assignments can tell a link for the
organization or for anyone from one for named people. A site that does
not allow links for anyone answers `PERMISSION_DENIED` to a request for one.

`GetGroup` reads one Entra group. `CreateGroup`, `UpdateGroup` and
`DeleteGroup` make, change and delete a group in the directory;
`AddGroupMember` and `RemoveGroupMember` change its direct members.

`GetItem` and `DownloadContent`, and drive items of an Extract pass, flatten
SharePoint list-item columns into typed `ListColumn`s (scalars and one-level
nested objects; `@odata.*` skipped). `ListChildren` stays a listing RPC and
does not fetch columns.

Reads ask Graph for an explicit property list, because `sharepointIds`,
`publication`, the `system` facet and the download URL only come when
selected. When Graph rejects that query (a 400 naming `$select`,
`$expand`, a query option or an unknown property) the read is answered
from Graph's default properties, and the entities lack those fields. That
is never silent: it is logged at WARNING, and the rpc ends with a typed
`DegradedProjections` message in its trailing metadata (key
`ai.pipestream.microsoft.v1.DegradedProjections-bin`) naming the route, the
rejected query, Graph's message and how many reads were answered that way.
A call whose reads were all answered in full carries no such trailer. Any
other 400 fails the rpc; it is not retried without the query.

## Connector platform

`MicrosoftConnectorGrpcService` (same port) serves
`ai.pipestream.integration.v1.ConnectorService` for the connector platform's
core (grpc-integration). An Extract pass is delta-driven: a pass without
cursors sweeps the connection's sites, drives and (with
`ExtractOptions.include_lists`) lists in full and marks each swept scope
complete, so the core reconciles what it no longer lists; a pass from the
cursors of the one before reads only what changed, deletes included. The
marker of a drive or list carries its cursor, and the connection-level marker
that of users and groups, so a pass that fails or is cancelled is resumed
after the scopes it finished; a drive or list without a cursor is swept in
full. After every page but the last of such a sweep a `ScopeProgress` says where
it goes on, and a pass whose `since` holds that as `sweep_cursor` goes on from
that page. It starts the sweep over when it reads other kinds or options than
the pass that sent it, or when Graph no longer takes the page's link. A site has
no cursor: its drives, lists, groups and admins are listed on every pass. A
drive whose delta link Graph rejects with `410 Gone` is swept again in full.
What a pass cannot read (a 403, a 404, a server error that outlasts the
retries, a record that cannot be mapped) is an `EntityError`, and the pass goes
on. An item is kept in its drive's or list's cursor and read again by the next
pass; above 200 such items the scope resumes from where it started instead. A
site, drive or list gets no marker and no new cursor. Refused credentials, a
401, throttling past its longest wait and an unreachable server end the pass.
The items of a delta page are read at the same time, within
`MICROSOFT_MAX_IN_FLIGHT`, and sent in the order of the page.
Entra users, groups and the direct members of groups are read only when the
pass's `kinds` name `user`, `group` or `group_member`: each kind by its own
Graph delta from the connection-wide cursor, in full without one (the
connection-level marker then lists `user` and `group`, so the core reconciles
them), else what changed since it. Only what the delta marks as removed is
deleted: Entra answers 404 for a new user or group for some seconds, so one the
delta names is read again after `MICROSOFT_READ_BACKOFF_MILLIS`, twice that and
so on, up to `MICROSOFT_READ_RETRIES` times, and after that it is an
`EntityError`, kept in the cursor and read again by every pass until it is read
or removed. A member of a group is an entity of its own with the group as its
scope and parent. When the delta names a group its members are listed in full,
page by page, and the group gets a marker, so the core can delete the members
the list left out; a member the delta marks as removed is sent as a delete. A
list that does not hold a user or group the delta names as a new member is read
again like a 404, and a group whose members cannot be listed is an
`EntityError` without a marker. Graph's list leaves out service principals, and
its delta says nothing of a member whose own object was deleted: that member
goes with the next pass that lists the group. A pass whose kinds name only
these reads no site. They need the Entra permissions of `DeltaUsers` and
`DeltaGroups`.
File bytes are not on the entity: the core reads them through `Fetch` when a
sink or hook asks for them (`EntityService.ReadContent`), so there is no
inline content limit in this process. Ledger, outputs and OKF bundles
belong to the core and its sinks; this process keeps no state of a pass.

## Change notifications

`MicrosoftChangeService` (same port) receives Graph change notifications
and streams them with `WatchNotifications`. The connector platform's
`WatchChanges` runs Extract passes on its own interval (default 15
minutes), and starts the next pass at once when a change notification
arrives for the tenant the watch reads (a change, a missed notification or
a removed subscription; within a second). Subscriptions belong to the
environment's connection, so a watch of another tenant runs on its
interval alone. With `full_pass_interval` a pass sweeps every site, drive and
list in full when that time has gone by, and the core deletes the rows of what
is no longer there. The role assignments of a deleted file or folder are only
found that way. Notifications need a receiver Graph can reach over HTTPS:

| Variable | What |
|---|---|
| `MICROSOFT_NOTIFICATION_PORT` | Port of the notification receiver (`/graph/notifications`, `/graph/lifecycle`); unset = receiver off |
| `MICROSOFT_NOTIFICATION_CLIENT_STATE` | Secret sent with every subscription and checked on every notification; required for the receiver and for `CreateSubscription` |
| `MICROSOFT_SUBSCRIPTION_RENEWAL` | `off` stops the server renewing its subscriptions; default on when a clientState is set |
| `MICROSOFT_SUBSCRIPTION_RENEW_BEFORE_MINUTES` | How long before its expiration a subscription is renewed, in minutes; default 1440. A value that is not a positive whole number stops the server at startup |

The server keeps its own subscriptions alive: the ones created through
`CreateSubscription` and, after a restart, the ones Graph lists with its
clientState (default connection at start, other connections when
`ListSubscriptions` or `GetSubscription` is called for them). Graph leaves the
clientState out of a listing, so each listed subscription the server does not
keep yet is read once more on its own. It renews each
to the longest expiration Graph allows before it expires and when Graph asks
for a reauthorization, and creates a subscription again when Graph no longer
has it. `ListSubscriptionRenewals` shows what it keeps and the last error. A
subscription that expires while the server is down is not created again.

`ListSiteChanges` reads the SharePoint change log of a site, its site
collection or one list from a change token. The log names what a drive
notification with security webhooks only hints at: the list item, list or
site whose role assignments or inheritance changed, and the group whose
members changed. Changes to SharePoint groups and their members are only in
the site collection's log, and name the group, not the member. It needs the
certificate credential.

## Permissions

[docs/permissions.md](docs/permissions.md) is the record of the least
privilege each rpc needs, and of which rows are proven against a real tenant.
In short: the connector app holds Graph and SharePoint Online
`Sites.Selected` and one grant per site (`read` to index, `write` to write
into lists that exist, `manage` to create lists and columns, `fullcontrol`
to read or change access control), plus Graph `User.Read.All`
and `GroupMember.Read.All` to read Entra users and groups and
`Group.ReadWrite.All` to change groups; rpcs that call SharePoint REST need
the certificate credential. Only the admin service
holds `Sites.FullControl.All`.

## Site grants (admin service)

The connector app holds `Sites.Selected` and sees only the sites it was
granted. `MicrosoftAdminService` (module `grpc-microsoft-admin`) hands out
those grants and is the only process that signs in with an identity holding
`Sites.FullControl.All`. Run it only when grants need to change.

| rpc | What it does | Graph |
|---|---|---|
| `ListSiteAppGrants` | Applications granted on a site, with their roles | `GET /sites/{id}/permissions`, `GET /sites/{id}/permissions/{id}` |
| `EnsureSiteAppGrant` | Gives an application exactly one role on a site (create, change, or leave alone); `dry_run` reports what would change | `POST` / `PATCH /sites/{id}/permissions` |
| `RevokeSiteAppGrant` | Removes an application's grants on a site | `DELETE /sites/{id}/permissions/{id}` |

| Variable | Required |
|---|---|
| `MICROSOFT_TENANT_ID` | yes |
| `MICROSOFT_ADMIN_CLIENT_ID` | yes |
| `MICROSOFT_ADMIN_CLIENT_CERT_PEM` | yes, unless the secret is set |
| `MICROSOFT_ADMIN_CLIENT_SECRET` | yes, unless the certificate is set |
| `MICROSOFT_ADMIN_GRPC_PORT` | no (default 9097) |
| `MICROSOFT_MAX_IN_FLIGHT` | no (most Graph requests in flight at a time, default 8) |
| `MICROSOFT_MAX_THROTTLE_WAIT_SECONDS` | no (longest wait of one request on 429 and 503 answers, default 300) |
| `MICROSOFT_READ_RETRIES` | no (how often a failed read is sent again, default 4) |
| `MICROSOFT_READ_BACKOFF_MILLIS` | no (wait before the first of them, default 500) |
| `GRPC_MAX_MESSAGE_BYTES` | no (the largest gRPC message accepted, default 2147483647) |
| `GRPC_TLS_CERT_FILE`, `GRPC_TLS_KEY_FILE`, `GRPC_AUTH_TOKENS` | yes, unless `GRPC_SECURITY=plaintext` (see [Transport security](#transport-security)) |

```
./gradlew :grpc-microsoft-admin:run
```

`./gradlew :grpc-microsoft-admin:liveAdminTest` runs the admin scenarios
against a real tenant (also needs `MICROSOFT_SITE_ID` and `MICROSOFT_CLIENT_ID`)
and records the scrubbed Graph exchanges under
`grpc-microsoft-admin/src/test/resources/recordings/admin`. The default `test`
task replays them with no network. Reading grants and the dry runs change
nothing; the create, change and revoke scenario runs only with
`MICROSOFT_ADMIN_LIVE_CHANGE=1`.

## Copilot connector (GCA)

A separate process that implements Microsoft's four connector services
(`ConnectorInfoService`, `ConnectionManagementService`,
`ConnectorCrawlerService`, `ConnectorOAuthService`). Each crawl is one
Extract run of a catalog connection of the connector platform core
(`EntityService.StartExtract`, then `WatchRun`). Microsoft credentials,
sites and drives belong to that connection; this process holds none.

Connector id (stable): `43760992-c66e-46bd-b937-b63e021aa63b`

To connect it, on the Windows computer the agent runs on:

1. Install Microsoft's
   [Graph connector agent](https://learn.microsoft.com/en-us/microsoft-365/copilot/connectors/connector-agent)
   and register it with an Entra app. The permissions the app needs are under
   [Who may read an item](#who-may-read-an-item).
2. Name the connector's port in
   `C:\Program Files\Graph connector agent\CustomConnectorPortMap.json` and
   restart the service `GcaHostService`:

   ```json
   { "43760992-c66e-46bd-b937-b63e021aa63b": "30303" }
   ```
3. Start the core and this process.
4. In the Microsoft 365 admin center, open Copilot, Connectors, Gallery,
   Created by your org, and create a connector that syncs from a data source.
   Enter the connector id and choose the agent. Choose Basic authentication
   and enter one of the connector's [secrets](#who-may-call-the-copilot-connector)
   as the password. The user name and the data source URL are not read.
5. Paste the custom configuration, and check it before you create the
   connection: the admin center does not let it be changed afterwards.
6. After the connection exists, set its incremental crawl: the choice made
   while creating it is not kept.

The custom configuration is this JSON (GCA does not interpret it):

```json
{
  "connectionId": "sharepoint-main",
  "folderPath": "/",
  "includeContent": false
}
```

`connectionId` is one of the connections `CONNECTOR_CONNECTION_IDS` names.
`folderPath` (default `/`, the whole drive) and `includeContent` (default
`false`) may be left out. A configuration with any other field, or a value of
another type, is a `ValidationFailure` that names it. `ValidateAuthentication`
checks that the core serves the Microsoft connector;
`ValidateCustomConfiguration` probes the connection `connectionId` names and
refuses a `folderPath` that no document library of it has.

Crawl checkpoints: `customMarkerData` is only ever the cursors an Extract
run ended with (base64url), those it was started with and those of its scope
markers, or empty. The agent stores the checkpoint of the last message that
carries an item and ignores that of a message without one, so the adapter
keeps the smallest item back and sends it last, with the cursors the run ended
with. Every item before it repeats the marker the request carried. A crawl
that sends no item leaves the agent with the checkpoint it had. An
incremental crawl hands the stored cursors
back as `StartExtractRequest.since`, so it is a delta pass: only what
changed since then, with each delete as a `DeletedItem`. With no stored
marker it is a full enumeration, which reports no deletes. A full crawl
never sends cursors. A run that does not end completed fails the crawl
with `DatasourceError` and no new checkpoint. When a completed run could not
read some entities, an incremental crawl ends with `PartialSuccess` and a full
crawl with `DatasourceError`, both with the run's cursors: GCA deletes what a
successful full crawl did not return, and retries after that error. The status
names the first entities that could not be read, with the reason.

The agent opens the first full crawl of a connection as two streams at the same
moment. The second follows the run of the first, and both carry the whole
crawl. While a run with another request covers the connection, a crawl ends
with `DatasourceError` and asks to be tried again: `ValidationFailure` would
make Microsoft give the connection up.

Item ids: an item is indexed as `<drive id>/<item id>`, and a `DeletedItem`
is sent under that same id, the native id of the deleted entity. A
delete that names no item cannot name what it removes: the
crawl ends with `DatasourceError` and no new checkpoint, since a delete
sent under any other id would be acknowledged and remove nothing.
Graph does not say which folder a deleted item was in, so a crawl of a
`folderPath` also sends the deletes from the rest of the library. The agent
takes a delete of an item it never had without an error.

Content: with `includeContent` on, a file's bytes become the item's content
only when they are text. That is `text/*` (not RTF), JSON, XML, YAML,
JavaScript and the `+json` / `+xml` types, with HTML and XHTML sent as
HTML. Office documents, PDFs and images are not text: their items carry
properties only until a parser service turns them into text. The bytes are
decoded strictly, by the byte order mark, then the media type's `charset`,
then the charset an HTML or XML document declares, then UTF-8. The crawl
reads the bytes of a text file of at most 3 MiB through
`EntityService.ReadContent`, at the revision its change carries, and sends
at most 3 MiB of UTF-8 text per item, less when the item's readers leave less
of the 4 MiB the agent takes in one message; a file the core cannot read leaves
only that item without content. An item whose content is not sent is still emitted,
and its crawl bit reports `PartialSuccess` with a message that names the
item, the reason (`NOT_TEXT`, `TOO_LARGE`, `NOT_READ`, `NOT_DECODABLE`, `MALWARE`)
and what was found. The last bit of the crawl counts those items. With
`includeContent` off, nothing is reported: no content was asked for.

```
INTEGRATION_GRPC_TARGET=localhost:9098    # the core; this is the default
CONNECTOR_CONNECTION_IDS=sharepoint-main  # required: the connections it crawls, separated by commas
CONNECTOR_AGENT_SECRETS=<secret>          # required: taken from the agent, separated by commas
CONNECTOR_GRPC_HOST=127.0.0.1             # default 127.0.0.1: this computer alone reaches it
CONNECTOR_GRPC_PORT=30303
GRPC_MAX_MESSAGE_BYTES=2147483647         # optional
GRPC_TLS_TRUST_FILE=tls/ca.pem            # signs the core's certificate
GRPC_CALL_TOKEN=<the connector's token>
./gradlew :grpc-microsoft-connector:run
```

To see what Microsoft indexed, open the connection in the admin center and
look an item up by its id under Index browser. It shows the item's properties
and its access list, and whether a given user may see it.

### Who may read an item

Every item a crawl sends carries an access list made from the site's own
security, so Microsoft 365 shows it to those who may read it in SharePoint.
SharePoint gives its security to an app that signs in with a certificate only,
so the connection needs `client_certificate_pem` and the site grant
`fullcontrol` ([docs/permissions.md](docs/permissions.md)); without the
certificate a crawl fails and says so.

The list comes from the role assignments that apply to the item: its own, or
those of the folder, library or site it inherits from.

| SharePoint | On the access list |
|---|---|
| A user | The user, by Entra object id |
| An Entra group (security group or Microsoft 365 group) | The group, by object id |
| The owners of an Entra group | Each owner who is a user |
| A SharePoint group | Each of its members, as in the rows above |
| A sharing link for named people | The people it was sent to |
| A site collection administrator | The user or group, on every item |
| A sharing link for the organization or for anyone | Nothing |
| A claim that names nobody in Entra, such as Everyone or Everyone except external users | Nothing |
| A permission level without View Items and Open Items, such as Limited Access | Nothing |

The agent takes object ids as they are, so its Entra app needs only
`ExternalConnection.ReadWrite.OwnedBy` and `ExternalItem.ReadWrite.OwnedBy`.
When it registers it also asks for `Directory.Read.All`, which it needs only
to look up sign-in names. A user SharePoint has no Entra id for grants nothing,
and the crawl bit names the user by the number the site gives them.

An item nobody is left for carries one entry that denies everyone. So does an
item whose role assignments the site would not give, and its crawl bit reports
`PartialSuccess` with what was not read. A SharePoint group, the
administrators or the owners of an Entra group that could not be read grant
nothing, and the bit names them. The last bit counts such items.

An incremental crawl also returns the items whose readers changed since the
last one, whether or not the files did: a grant or its removal, a move to a
folder with other readers, a member who joined or left a SharePoint group,
another administrator or group owner.
Members who join or leave an Entra group change no item, because the group is
on the list. When the readers of a whole library change, all of it is
returned. What each library compares with is in the crawl's checkpoint: about
14 bytes for each file or folder with role assignments of its own. The agent
takes 4 MiB in one message, so a crawl whose checkpoint is over 3 MiB fails
and asks for a connection with fewer sites.

### Who may call the Copilot connector

The channel to the core follows the
[transport settings](#transport-security): TLS and the process's call token,
or plaintext under `GRPC_SECURITY=plaintext`. The port the agent calls is the
one exception to them, because the agent's gRPC client
[runs on the same computer](https://learn.microsoft.com/en-us/graph/custom-connector-sdk-sample-overview)
as the connector, speaks no TLS and sends no header of ours. What it does send
is the credentials the administrator entered, as
[`AuthenticationData`](https://learn.microsoft.com/en-us/graph/custom-connector-sdk-contracts-common#authenticationdata)
in every request that reads anything. So the port is guarded like this:

- **It listens on the loopback address.** In a container, set
  `CONNECTOR_GRPC_HOST=0.0.0.0` and publish the port on the host's loopback
  address (`-p 127.0.0.1:30303:30303`).
- **It takes a secret.** The password of the request's Basic credentials must
  be one of `CONNECTOR_AGENT_SECRETS`, compared in constant time. Any other
  request is answered with `AuthenticationIssue` before the core is called, and
  a log line names the method and not what was sent. A secret is visible ASCII
  without a comma; make it with `openssl rand -hex 32`. To change it, add the
  new one, enter it in the admin center, then remove the old one; the process
  reads them when it starts.
- **It crawls the connections it is set up for.** A configuration that names
  one not in `CONNECTOR_CONNECTION_IDS` is a `ValidationFailure`.
- **No request names the core.** `INTEGRATION_GRPC_TARGET` alone does, so no
  caller can have the connector's call token sent to a host of theirs.

The process does not start without `CONNECTOR_CONNECTION_IDS` and
`CONNECTOR_AGENT_SECRETS`. Two services answer without the secret, because
their requests have no credentials: gRPC health, and Microsoft's
`ConnectorInfoService`, which returns the connector id above and an empty
health answer. There is no reflection service on this port.

What this stops: another user or program of the computer that reaches the port
cannot read the tenant's files through it, start crawls, or find out which
connections there are. What it leaves:

- Whoever holds a secret can crawl every connection in
  `CONNECTOR_CONNECTION_IDS`, whichever of the secrets it is. Connections that
  need separate administrators need separate processes.
- The secret crosses the port in plaintext. An administrator of the computer
  can read it there, as they can read the process's environment. On any address
  but loopback, so can whoever sees the network's traffic.
- The secret is inside the request, so a request is received before it is
  refused. `GRPC_MAX_MESSAGE_BYTES` is the most memory one can take.
- The secret decides who may crawl. Who may see what was crawled is on
  [each item's access list](#who-may-read-an-item), for Microsoft 365 to
  enforce: whoever holds the secret reads every item.

## MCP tools

`grpc-microsoft-mcp` registers `MicrosoftMcpToolProvider`
(`META-INF/services/ai.pipestream.mcp.McpToolProvider`). Put its jar, with
`grpc-microsoft-api`, on the classpath of the combined `grpc-mcp` server
from grpc-integration (for the Docker image: `/opt/mcp/ext`) and it adds:

```
microsoft_get_me
```

The server dials `MICROSOFT_GRPC_TARGET` (default `localhost:9096`). To
run that server with the Microsoft tools from this repo (plus the core's
`catalog_*`, `entity_*` and `ledger_*` tools, which dial
`INTEGRATION_GRPC_TARGET`):

```
MCP_PORT=8090
MICROSOFT_GRPC_TARGET=localhost:9096
INTEGRATION_GRPC_TARGET=localhost:9098
GRPC_TLS_CERT_FILE=tls/mcp.pem      # the endpoint is HTTPS with it
GRPC_TLS_KEY_FILE=tls/mcp.key
GRPC_TLS_TRUST_FILE=tls/ca.pem      # signs the certificates of the proxy and the core
GRPC_CALL_TOKEN=<the MCP server's token>
MCP_AUTH_TOKENS=<token>             # the clients of the endpoint
./gradlew :grpc-microsoft-mcp:run
```

## Proto lint (Buf)

`grpc-microsoft-api` lints with Buf **STANDARD** plus **COMMENTS**.
Microsoft's GCA `Contracts/` tree is a frozen MIT copy of their wire and is
**not** in the Buf workspace. Its proto package stays
`Microsoft.Graph.Connectors.Contracts.Grpc`.

```
buf lint
```

## Build and tests

Java 25 toolchain. `./gradlew build` is the fake/unit suite plus javadoc
(`-Xdoclint:all -Xwerror`) and never talks to Graph. Every compiler
warning and Gradle deprecation fails the build.

The live smoke is **read-only**, excluded from `test`, and skips unless
credentials are in the environment:

```
./gradlew :grpc-microsoft-service:liveSmokeTest
```

It uses **Entra application** (client credentials), not a user mailbox
login. `/me` does not exist on an app-only token, so the probe is
`ListSites` and, when a site id is known, `ListDrives`. The app registration
and what it must hold are in [docs/permissions.md](docs/permissions.md).

The live write test is opt-in. It calls every write RPC inside one new
folder (`pipestream-live-write-<timestamp>-<random>` at the drive root)
and one new list of the same name, removes both at the end, writes
`build/live-write.md`, and records the scrubbed Graph exchanges that the
default tests replay (see
`grpc-microsoft-service/src/test/resources/recordings/README.md`). It needs write permission on the site and skips
unless `MICROSOFT_SITE_ID` and `MICROSOFT_LIVE_WRITE=1` are set next to
the credentials:

```
MICROSOFT_LIVE_WRITE=1 ./gradlew :grpc-microsoft-service:liveWriteTest
```

`scripts/live-stack.sh` runs the images of the core, the OKF sink and this
connector in the core's compose stack (`compose/compose.yml` of
grpc-integration, with `compose/connector.yml` of this repository), under TLS
and with caller tokens, and runs Extract passes over the site through them. It
checks that every row reaches the OKF bundle with the bytes Graph serves for
its files, and that a pass from the stored cursors and a second full pass
deliver nothing. It then starts the Copilot connector and crawls the site
through it with Microsoft's contracts, as the agent would: refused without the
secret or for another connection, else every drive item with its readers, and
the text of the fixture file. With `MICROSOFT_LIVE_WRITE=1` it also watches
the site with a full sweep every two minutes, around a new file with role
assignments of its own that it deletes; otherwise it reads the tenant only. It
removes the stack at the end:

```
CORE_IMAGE=grpc-integration SINKS_IMAGE=grpc-integration-sinks CONNECTOR_IMAGE=grpc-microsoft \
  MICROSOFT_SITE_ID=... scripts/live-stack.sh
```

With `MICROSOFT_CLIENT_CERT_PEM` set the passes read site security too;
without it the Copilot crawl is expected to fail.

`scripts/live-stack.sh --sweep` (in CI, `run_live_stack_sweep`) breaks a full
pass twice inside the document library, which needs more than 400 files: it
kills the core, whose run goes on when it is back, and then the connector, which
fails the run, and starts another. Each time the library is read on from the
delta page it had reached, and the last run completes it and deletes no row. A
hook on every drive item is frozen all the while: the runs, the cursors and the
deliveries do not wait for it, and once it goes on and refuses its calls, the
failure is on the row of each item. It reads the tenant only.

### GitHub Actions secrets

After they are set, `live-microsoft` runs on same-repo PRs and pushes
(fork PRs never receive secrets). Missing secrets skip the step.

| Secret | Required |
|---|---|
| `MICROSOFT_TENANT_ID` | yes |
| `MICROSOFT_CLIENT_ID` | yes |
| `MICROSOFT_CLIENT_SECRET` | yes, unless the certificate is set |
| `MICROSOFT_CLIENT_CERT_PEM` | no (private key and certificate PEM; used instead of the secret when set) |
| `MICROSOFT_SITE_ID` | no (first `ListSites` hit is used for drives) |
| `MICROSOFT_DRIVE_IDS` | no |

`MicrosoftService` and the change service serve the environment's
connection only. A saved connection reaches the connector through
`ConnectorService` (`Probe`, `InvokeAction` and the rest), whose
`ConnectorSecrets` carry the same choice: `client_secret`, or
`client_certificate_pem` to sign in with a certificate. SharePoint site
security reads need the certificate.

Do not paste tokens into issues, PR text, or agent chat.

## Docker

```
docker build -t grpc-microsoft -f Dockerfile.microsoft .
docker build -t grpc-microsoft-connector -f Dockerfile.connector .
docker build -t grpc-microsoft-admin -f Dockerfile.admin .
# build against a local core checkout instead of the published snapshots:
docker build --build-context integration=../grpc-integration -t grpc-microsoft -f Dockerfile.microsoft .
```
