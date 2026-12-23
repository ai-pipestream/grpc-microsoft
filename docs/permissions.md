# Permissions the service identity needs

The least privilege each rpc needs in Microsoft 365, and how each row is
known. Update this file in the same pull request that adds an rpc or changes
what an identity must hold; `PermissionsDocTest` fails the build when an rpc
is not named here.

- **Proven**: passed, or was refused, in a live run against the test tenant.
- **Assumed**: from Microsoft's documentation or by inference; never tried.

Last checked against the test tenant: 2026-11-30. On 2026-11-27 the test app's
site grant was set to `read`, `write` and `manage` in turn for one read-only
coverage run each, and to `manage` for one write run (`ci` workflow:
`run_live_admin`, `live_admin_set_role`, `run_live_coverage` or
`run_live_write`, `live_admin_restore_role`), then put back to
`fullcontrol`. The test site keeps one sample file and one list item for
these runs (`run_live_fixture`). Writes that need no new list were then
tried next to that fixture with `read` and `write` (`run_live_grant_probe`),
and on 2026-11-29 the sharing rpcs that name people with `write`. On
2026-11-30 the change rpcs were run with `write` and `read`
(`run_live_changes`); such a run leaves out the writes its grant refuses.

## Identities

Two app registrations, both single tenant, application permissions with
admin consent. No signed-in user.

| Identity | Holds | Credential |
|---|---|---|
| Connector app (`MicrosoftService`, `MicrosoftChangeService`) | Graph `Sites.Selected`; SharePoint Online `Sites.Selected`; one grant per site (below). For Entra reads also Graph `User.Read.All` and `GroupMember.Read.All` | Certificate. A client secret is enough only while no rpc that calls SharePoint REST is used |
| Admin app (`MicrosoftAdminService`) | Graph `Sites.FullControl.All` | Certificate or client secret |

- Graph roles do not carry over to SharePoint REST: the SharePoint Online
  `Sites.Selected` role is granted separately (proven).
- SharePoint REST refuses an app-only token obtained with a client secret, so
  those rpcs answer `FAILED_PRECONDITION` without the certificate (proven).
- The site grant is given to the connector app by the admin service
  (`EnsureSiteAppGrant`), per site, with one role: `read`, `write`, `manage`
  or `fullcontrol`.
- Not needed: Graph `Sites.Read.All`, `Sites.ReadWrite.All`, `Files.Read.All`.
  They were removed from the test app on 2026-11-22 and every site-scoped rpc
  still passes (run 45031978792).
- The test connector app's "configured permissions" list in the Entra portal
  names the same application permissions as are granted (corrected
  2026-11-29), so "Grant admin consent" there adds nothing.
- Consenting to application permissions needs a Global Administrator or a
  Privileged Role Administrator (assumed).

## Connector app: by rpc

Graph `Sites.Selected` plus the site grant in the second column. "REST" means
the rpc calls SharePoint REST and also needs SharePoint Online
`Sites.Selected` and the certificate.

| rpcs | Least site grant | How it is known |
|---|---|---|
| `GetSite`, `ListSubsites`, `ListDrives`, `GetDrive`, `ListChildren`, `GetItem`, `DownloadContent`, `ListItemVersions`, `DeltaDriveItems`, `ListLists`, `GetList`, `ListListItems`, `GetListItem`, `DeltaListItems`, `ListColumns`, an Extract pass without `include_security` (the reads `Sync` was proven with before Extract replaced it), `ListPermissions` on a drive item, folder, list or list item | `read` | Proven with `read` (run 46050704996) and `manage` (run 46050146348). `ListItemVersions` and the downloads were read on a file. `ListColumns` of a list's own content type was read with `fullcontrol` only (run 46052139239) |
| `UploadItem`, `CreateFolder`, `UpdateDriveItem`, `DeleteDriveItem`, `RestoreDriveItemVersion`, `CopyDriveItem` | `write` | Proven: `UploadItem`, `UpdateDriveItem` and `DeleteDriveItem` pass with `write` (run 46065040742) and the upload is refused with `read` (run 46064204864). The whole row is proven with `manage` |
| `CreateListItem`, `UpdateListItemFields`, `DeleteListItem`, `Mutate` | `write` | Proven: pass with `write` (run 46065040742), refused with `read` (run 46064204864) |
| `EnsureList`, `EnsureColumns` | `manage` | Proven: 403 with `write`, pass with `manage` (run 45016824098) |
| Hyperlink and term columns in `EnsureColumns`, hyperlink values in any list item write (REST) | `manage` | Proven with `manage` (run 46051076476). Graph refuses these, so they go through REST |
| `ListSiteGroups`, `GetSiteRoleInheritance`, `ListSiteRoleDefinitions`, `ListSiteChanges` (REST) | `read` | Proven with `read` (run 46048663953) |
| `ListSiteGroupMembers`, `ListSiteRoleAssignments`, an Extract pass with `include_security` (REST) | `fullcontrol` | Proven: refused with `read`, `write` and `manage` (runs 46048663953, 46049284457, 46050146348), pass with `fullcontrol` (run 45038404991) |
| `ListPermissions` on a site | `fullcontrol` | Proven: refused with `read`, `write` and `manage` (same runs), pass with `fullcontrol` (run 45065737777) |
| `SetSiteRoleInheritance`, `CreateSiteGroup`, `DeleteSiteGroup`, `AddSiteGroupMember`, `RemoveSiteGroupMember`, `AddSiteRoleAssignment`, `RemoveSiteRoleAssignment` (REST) | `fullcontrol` | Proven: `SetSiteRoleInheritance` and `CreateSiteGroup` are refused with `manage` (run 46051076476), so the steps that build on them did not run there. The whole row passes with `fullcontrol` |
| `CreateSharingLink`, `GetPermission`, `DeletePermission` | `write` | Proven: a view link for the organization is created, read and removed with `write` (run 46065040742); the create is refused with `read` (run 46064204864). `GetPermission` on its own passes with `read` (run 46353503253). A link of scope anonymous is refused by the test site (`sharingDisabled`), so that case is not proven |
| `InviteRecipients`, `UpdatePermission`, `GrantLinkAccess`, `RevokeLinkAccess` | `write` | Proven: a directory group is invited without mail, its role changed and removed, and a directory user is put on a link and taken off, all with `write` (runs 46319099057, 46340932016). `GrantLinkAccess` needs `share_id` from the create answer there: with `write` and with `manage` Graph returns a link's share id when the link is created but not when it is read, and without `share_id` the rpc answers `FAILED_PRECONDITION` (runs 46340932016, 46352370002). With `fullcontrol` the read returns it and the rpc passes with and without `share_id` (run 46339984458). With `read` not tried |
| `CreateSubscription`, `GetSubscription`, `ListSubscriptions`, `UpdateSubscription`, `ReauthorizeSubscription`, `DeleteSubscription` on a drive | `read` | Proven with `read`: a subscription on a drive with security notifications is created, read, listed, renewed, reauthorized and deleted (run 46363065146). Its notifications were received with `write` (runs 46354153201, 46358263259); with `read` the run cannot change a file, so none was awaited. Microsoft documents `Files.ReadWrite.All`; the site grant was enough. A subscription on a list was not tried |
| `ConnectorService.WatchChanges` | What its Extract passes need (rows above and, for the kinds `user`, `group` and `group_member`, the `DeltaUsers` and `DeltaGroups` rows below) | By construction: each pass is an Extract pass. Notifications were received with `write` (runs 46354153201, 46358263259) |
| `WatchNotifications`, `ListSubscriptionRenewals` | Nothing in Microsoft 365: they read the server's own state | By construction |

Not tied to a site grant:

| rpcs | Needs | How it is known |
|---|---|---|
| `ListUsers`, `DeltaUsers`, an Extract pass whose kinds name `user` | Graph `User.Read.All` | Proven with both Entra permissions held (run 45031066801). Each alone not tried. The Extract pass sends the same Graph requests; not run live |
| `ListGroups`, `DeltaGroups`, `ListGroupTransitiveMembers`, `ListGroupOwners`, an Extract pass whose kinds name `group` or `group_member`, the owners of an Entra group in an Extract pass with `include_security` | Graph `GroupMember.Read.All` | Same |
| `ListUserTransitiveMemberOf`, subscriptions on a user, a group or a group's members | Graph `User.Read.All` and `GroupMember.Read.All` | Proven |
| `GetGroup`, `CreateGroup`, `UpdateGroup`, `DeleteGroup`, `AddGroupMember`, `RemoveGroupMember` | Graph `Group.ReadWrite.All` | Proven with it held (write run 46043082830, changes run 46043716533). `GetGroup` with `GroupMember.Read.All` alone not tried |
| `ListSites`, `ListAllSites`, `DeltaSites` | Graph `Sites.Read.All` (tenant-wide) | Proven refused with `Sites.Selected`. Outside the minimal set: name the sites in the configuration instead |
| `GetTermStore`, `ListTermGroups`, `ListTermSets`, `ListTerms` | A signed-in user (delegated) | Not proven. Graph does not serve the term store to an application token (run 45095625449) |
| `GetMe` | A signed-in user (delegated) | Proven: `FAILED_PRECONDITION` with an application token |

So the smallest working sets are:

| Use | Site grant | Entra permissions | Certificate |
|---|---|---|---|
| Index content | `read` | none | no |
| Index content with its access control | `fullcontrol` | `User.Read.All`, `GroupMember.Read.All` | yes |
| Write files, list items and sharing links into lists and libraries that exist | `write` | none | no |
| Also create lists and columns | `manage` | none | for hyperlink and term columns |
| Change SharePoint groups and role assignments | `fullcontrol` | none | yes |

## Admin app

| rpcs | Needs | How it is known |
|---|---|---|
| `ListSiteAppGrants`, `EnsureSiteAppGrant`, `RevokeSiteAppGrant` | Graph `Sites.FullControl.All` | Proven: a grant was created, changed and revoked (runs 45037974601, 45043224505) |

The admin app has no Entra permission and cannot list users or groups
(proven). It needs no SharePoint Online role: the test admin app's was
removed on 2026-11-29 and it changed a grant after that (run 46316051787).
It runs as its own process and only when grants change.

## Open

- A notification received while the site grant is `read`: the run cannot
  change a file with that grant, so it awaited none.
- A link of scope anonymous: the test site refuses it.
- `Group.ReadWrite.All` is tenant-wide: it lets the app change every group.
  Leave it out unless the Entra group writes are used.
- `GetGroup` with `GroupMember.Read.All` alone.
