# Duty and pool matrix — plan

One page that shows every manager as a row and every shop as a column. The first column is the
manager's duty; each shop cell is the manager's membership of that shop's call pool. The same
view is available in the app to managers who have the "manage pools and duty" permission.

## What exists today

- Pool membership: `shop_manager(shop_id, manager_id, owner_id)`. A shop is also covered by its
  primary manager, `shops.manager_id`, which is set on the shop edit page.
- Duty: `manager_duty`. No row means on duty.
- Write primitives: `addManagerToShopPool`, `removeManagerFromShopPool`, `setManagerDuty`
  (DataBase.kt), and the routes `POST /managers/pool/add`, `/managers/pool/remove`,
  `/managers/duty` (WebAdmin.kt). `/managers/duty` is committed (1027aac) but not deployed.
- A pool change calls `reprovisionRouting()`, which regenerates the dialplan.
- `/availability` shows duty and coverage read-only.
- Shops with a phone line: `getAllConfiguredShopTelephonyConfigs()` (IMSI set).
- The app already has one per-manager permission, `managers.web_admin_access`, exposed through
  `GET /api/mobile/me` and used to show the "Web backend" drawer item. That item opens the web
  admin in a WebView, which needs the shared admin password.

## Part 1 — Web admin page `/managers/matrix`

Layout:

| Manager | On duty | Shop 1 | Shop 2 | ... |
|---------|---------|--------|--------|-----|
| Jiji    | [x]     | [x]    | [ ]    |     |
| Sky     | [ ]     | [x]    | [x]    |     |

- Rows: the owner's managers (all managers when no owner is impersonated), sorted by name.
- Columns: every shop of the owner, sorted by id. A shop without a phone line gets a "no line"
  mark in its header; its checkboxes still work but have no effect on calls.
- A cell where the manager is the shop's primary manager is shown checked and disabled, marked
  "primary". The primary manager is changed on the shop edit page, not here.
- Under the table: per shop, how many pool members are on duty, with a red mark at 0, the same
  rule as the coverage table on `/availability`.

Saving:

- One form, one Save button. The form carries each cell's value as loaded in hidden fields, and
  the server applies only the cells that differ from the loaded value. A duty change made in the
  app after the page was loaded is therefore not overwritten by an untouched checkbox.
- Pool changes: one `reprovisionRouting()` after all cells are applied, not one per cell.
- Duty changes: no reprovisioning (routing reads duty per call).
- After saving, redirect back to the page with a line saying what changed, for example
  "Sky off duty; Cat removed from shop 5".
- Owner scoping: the same checks as `changePool` / `changeDuty`. Cells for a manager or shop of
  another owner are refused.

Code:

- `DataBase.applyPoolAndDutyChanges(changes)` — applies a list of cell changes in one
  transaction, so a failure part-way leaves nothing half applied.
- WebAdmin: `get("/managers/matrix")`, `post("/managers/matrix")`, a nav link next to
  Managers and Availability.
- The `/availability` hint "Managers set duty in the app" is updated to name the matrix page.

## Part 2 — Permission for the app

A new manager column, `can_manage_pools INTEGER NOT NULL DEFAULT 0`, set with a checkbox on the
manager edit page (admin and owner versions), next to the existing web-backend checkbox. Ticked
for Jiji and Kresten by you, on that page.

`web_admin_access` is not reused: it means "may open the full web admin", which needs the shared
admin password, and gives everything. The new flag gives only this page.

`GET /api/mobile/me` returns `canManagePools`.

## Part 3 — App screen

Backend, JWT-authenticated, manager role only, checked against `can_manage_pools` on every call
(the flag is read from the database, not from the token, so removing it takes effect at once):

- `GET /api/mobile/pools` → `{ shops: [{id, name, hasLine}], managers: [{id, name, onDuty,
  shopIds: [...], primaryShopIds: [...]}] }`, scoped to the caller's owner.
- `POST /api/mobile/pools` → body `{ changes: [{managerId, shopId?, field: "duty"|"pool", value}] }`,
  the same changed-cells-only rule and the same `applyPoolAndDutyChanges`.
- A 403 for a manager without the flag. Every applied change is logged with the acting
  manager's id: `[Pools] by=mgr2 manager=6 duty=false`.

App (ShopManager):

- Drawer item "Call pools", visible when `me.canManagePools` is true, same pattern as
  `nav_web_admin`.
- A native screen, not a WebView, so no admin password is involved. A phone is too narrow for
  eight shop columns, so the screen is a list with one card per manager: name, a duty switch,
  and the shop checkboxes underneath. Changes are kept locally and sent with a Save button;
  swipe down reloads.
- Ships as an app release through the edge App updates page (needs your go-ahead, RULE 2).

## Tests

- DataBase: applying a mixed change list; a change equal to the current value does nothing;
  a primary-manager cell is refused; a manager or shop of another owner is refused; one
  failing change rolls back the whole list.
- Routes: a manager without `can_manage_pools` gets 403 on both mobile routes; with it, GET is
  scoped to the caller's owner.

## Order of work

1. Part 1 (web page) + the DataBase function + tests. Deploy (also deploys `/managers/duty`).
2. Part 2 + the two mobile routes + tests. Deploy.
3. Part 3 app screen. Install on the S21 for you to try, then publish on your go-ahead.

Parts 1 and 2 can go in one deploy if you prefer fewer backend restarts.

## Open points

- Deploying: my last two deploy attempts were refused by the permission classifier. Each deploy
  here may need you to run the scp and restart commands.
- Pool changes regenerate the dialplan, as the shop form already does. Saving the matrix once
  per edit session keeps that to one regeneration per Save.
