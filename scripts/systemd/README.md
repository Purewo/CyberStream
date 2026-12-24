# CyberStream managed storage units

These units attach the existing local AList and OpenList instances to
`cyberstream-backend.service`. They do not install provider binaries, create
accounts, change credentials or initialize new databases.

Render `@USER@`, `@GROUP@` and `@HOME@` from the backend service's runtime user
before installing the `.service.in` files as `.service` files in
`/etc/systemd/system/`. The current deployment uses `pureworld`, `pureworld`
and `/home/pureworld`.

Install `../wait_managed_storage.py` at
`/usr/local/lib/cyberstream/wait_managed_storage.py`, readable by the runtime
user. Install `cyberstream-managed-storage.conf` at
`/etc/systemd/system/cyberstream-backend.service.d/20-managed-storage.conf`.
Validate the rendered units with `systemd-analyze verify`, then run
`systemctl daemon-reload`.

Before the first managed start, back up existing configuration and stop any
verified standalone processes using the same binaries and data directories.
Keep the existing data directories, permissions and loopback addresses.

Start only `cyberstream-backend.service`: `Requires` pulls in both dependencies,
and `After` waits for their `ExecStartPost` readiness checks. `PartOf` propagates
backend stop/restart to the dependencies, and `StopWhenUnneeded` releases them
when no service needs them. Do not independently enable these units; they have
no `[Install]` section.

The installed backend must use `scripts/backend_service.sh run` as its
foreground entry. The project script delegates lifecycle commands to systemd
when the backend unit is installed. Direct Python development commands do not
activate systemd dependencies.

Verify a cold backend start, a project restart, and a project stop followed by
start. Wait for propagated stop jobs to finish before checking listeners.
The expected addresses are `127.0.0.1:5244` and `127.0.0.1:5245`; backend health
must pass after both dependencies become ready.
