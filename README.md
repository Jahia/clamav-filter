# ClamAV Filter

A Jahia module that scans uploaded files against a [ClamAV](https://www.clamav.net/) antivirus daemon and blocks any upload containing detected malware.

## Requirements

- Jahia 8.2.3.11 or later
- A running ClamAV daemon reachable from the Jahia server
- `graphql-dxm-provider` module

## Installation

1. In Jahia, go to **Administration → Server settings → System components → Modules**
2. Upload the JAR **clamav-filter-X.X.X.jar**
3. Verify the module status is **Started**

## Configuration

The module reads its settings from the OSGi configuration file:

```
$JAHIA_DATA_DIR/karaf/etc/org.jahia.community.clamav.cfg
```

| Property             | Default     | Description                                                    |
|----------------------|-------------|----------------------------------------------------------------|
| `host`               | `localhost`  | Hostname or IP address of the ClamAV daemon                  |
| `port`               | `3310`       | Port of the ClamAV daemon                                     |
| `connection_timeout` | `2000`       | Maximum time (ms) to wait when connecting to the daemon       |
| `read_timeout`       | `20000`      | Maximum time (ms) to wait for the scan response               |
| `max_buffered_bytes` | a quarter of the JVM maximum heap, at least `104857600` | Total size (bytes) of the uploads held in memory for scanning at the same time. Must be at least `104857600` (100 MB, the largest accepted upload). |

Changes to the configuration file are applied immediately — no restart required.

### Admin UI

Settings can also be edited directly in the Jahia administration panel:

**Administration → Server Health → ClamAV Antivirus Settings**

The UI allows editing all four settings, saving them, and testing the connection to the daemon. The connection is tested automatically when the page opens. The file scan test section is disabled when the daemon is not reachable.

## How it works

1. When a file is uploaded through Jahia, the filter intercepts the request. The scan gate is **deny-by-default**: every request carrying a body is scanned unless its media type is explicitly exempt.
   - Standard `multipart/form-data` uploads (Media Manager, Spring Webflow, etc.) are parsed and every uploaded part is scanned, including multiple files posted under the same field name. Scanning is **not** conditional on any client-supplied request parameter, so it cannot be disabled by the uploader.
   - Every other request body is scanned whole, whatever the HTTP method and whatever the declared content type — `application/octet-stream` (Jahia Forms uploads to `/modules/forms/live/fileupload`), `PUT` bodies (WebDAV and raw-body JCR REST binary writes), and equally a `PATCH`, a `POST` declaring `application/pdf`, or a body with no declared type at all.
   - The only exemptions are Jahia's own structured-API transports, which carry parsed request data rather than a file: `application/json` (and any `+json` type), `application/x-www-form-urlencoded`, `application/graphql`, and `text/x-gwt-rpc` (the GWT-RPC transport behind jContent, Content Manager and Page Composer). Requests with no body are forwarded without contacting the daemon.
2. The request body is buffered (capped at 100 MB per request, and at `max_buffered_bytes` for all uploads in progress together) and forwarded to the ClamAV daemon over TCP using the `INSTREAM` command. The wrapped request is forwarded downstream so the bytes scanned are the bytes consumed by Jahia (no TOCTOU gap).
3. Responses:
   - Threat detected → **HTTP 403 Forbidden**, signature logged.
   - Body exceeds the configured maximum (declared `Content-Length` or streamed bytes) → **HTTP 413 Payload Too Large**.
   - ClamAV unreachable (daemon down, wrong host/port, timeout) → **HTTP 503 Service Unavailable** (fail-closed; uploads are never silently passed through). The daemon is checked before a body of declared length is read.
   - The uploads already in progress fill `max_buffered_bytes` → **HTTP 503 Service Unavailable**; the client can retry once they complete.

## Security events for a SIEM

The module posts an event on the OSGi event bus of Jahia for each upload that it refuses. The module
[Security Event Log](https://github.com/Jahia/security-event-log) writes the event to its JSON log,
which a SIEM can read. There is nothing to configure, and Security Event Log is optional. When it is
not installed, the event bus drops the events.

The topic is `org/jahia/community/security/audit/UPLOAD_REFUSED`. The category is `malware`, and the
outcome is `denied`. The field `reason` tells why the module refused the upload:

| Reason | HTTP status | Meaning |
|--------|-------------|---------|
| `malware` | 403 | ClamAV found malware, and the field `malwareName` gives its name. An event with no `malwareName` means that ClamAV gave an answer that the module does not know. |
| `scannerUnavailable` | 503 | ClamAV did not answer, or it reported an error. |
| `tooLarge` | 413 | The body is larger than the scan limit. |
| `bufferFull` | 503 | The uploads in progress fill `max_buffered_bytes`. |
| `scanError` | 500 | The module could not read the body, for example because the client closed the connection. |

The event also has the fields `actor`, `sourceIp`, `path` and `method`. The `actor` is `guest` for a
visitor who is not signed in. When [Sudo](https://github.com/Jahia/jahia-sudo) runs the request as
another account, the `actor` is the real user and `effectiveUser` is that account. The event never has the name or the content of a file.

A client can repeat a refused upload at will, so each node limits the events. In a minute, it posts 100
events with the reason `malware`, and at most 10 of them for each address. It posts 10 events for each
other reason. The next event with the same
reason has the field `silencedEvents`, the number of events that the node left out.

## Security considerations

- **Upload coverage.** The gate is deny-by-default: any request carrying a body is scanned regardless of HTTP method or declared content type. Only `application/json` (and `+json`), `application/x-www-form-urlencoded`, `application/graphql` and `text/x-gwt-rpc` are exempt, so that a ClamAV outage does not fail-close Jahia's own API, login and authoring-UI traffic; GraphQL *file* uploads use multipart and are scanned. Bodies with no content, and `GET`/`HEAD` requests that declare no length, are forwarded untouched. Any ingestion path that does not traverse this servlet filter (content pushed by server-side code, imports, provisioning) is still outside the filter's reach — defend those separately if your deployment exposes them.
- **ClamAV is a hard dependency of the upload paths.** Because the filter is fail-closed, every request shape it scans returns `503` while the daemon is unreachable. That now includes `text/*` (other than `text/x-gwt-rpc`), `application/xml`, image and document content types, and any `PATCH`/`DELETE` carrying a body. It also includes the multipart provisioning API (`/modules/api/provisioning`), which has been scanned since the SEC-141 change — module deployment through that API fails while ClamAV is down. Size and monitor the daemon accordingly.
- **Memory ceiling.** Each upload in progress is buffered in heap up to the 100 MB cap, and all of them together hold at most `max_buffered_bytes` (by default a quarter of the JVM maximum heap). An upload that does not fit while others are in progress is answered `503`. Raise the setting if your deployment runs many large uploads at the same time and has the heap for them.
- **Outbound connection primitive.** The configurable `host`/`port` is used to open a raw TCP socket from the Jahia server. Because the daemon normally runs on `localhost` or a private network, the module does **not** block private/loopback/link-local targets. Treat the `clamavAdmin` permission that guards the settings and test endpoints as granting a server-side outbound-connection capability, and restrict it accordingly. The module ships an assignable `clamav-filter-administrator` role granting only `administrationAccess` + `clamavAdmin`, so this capability can be delegated without granting full server `admin`.

## Testing

Start a local ClamAV daemon with Docker:

```bash
docker run --interactive --tty --rm --publish 3310:3310 --name clamav clamav/clamav:stable
```

Wait for the container to print `socket found, clamd started.` before testing.

To trigger a detection, use the [EICAR test file](https://www.eicar.org/download-anti-malware-testfile/) — a standard, harmless file that every compliant antivirus engine flags as malware.

## Building from source

Requirements: JDK 17+, Maven 3.x, Node.js v22, Yarn 4 (through Corepack: `corepack enable`). The module needs app-shell 4.1 on the Jahia side.

```bash
mvn clean install
```

The frontend assets are built automatically via the `frontend-maven-plugin` as part of the Maven build.
