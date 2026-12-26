# What telemetry shows

> Show everything except secrets and listed personal fields. Always say who, by user id.

Logs, spans, error texts and `/admin/jobs` follow this one rule, in every environment. When something goes wrong in production, the data that explains it is already there: ids, amounts, bodies, SQL values, task payloads.

- **Secrets** (passwords, tokens, keys, PINs, card numbers) are masked wherever they are named, whatever the settings.
- **Personal fields** (full names, emails, phones, postal addresses, birth dates, avatars, national ids) are replaced by `REDACTED`, under the names in `Masking.personal`.
- **Everything else is shown**, IP addresses, user agents and fields nobody has listed included. When in doubt, show.

What is left is still personal data under the GDPR: a user id, an IP address, or a note somebody typed leads to a person. Masking lowers the harm of a leak; it doesn't make the logs anonymous. [deployment.md](deployment.md#logs-and-traces-hold-users-data) says who may read them and how long to keep them, and [the switch below](#leaving-contents-out) is for data that must not be in them at all.

| Where | What it shows |
|---|---|
| Log lines | `user_id` on every line written after the sign-in check of a request |
| Inbound requests and responses | method, URL, headers and body, masked; at the level in `logging.loglevel-request-response` |
| Inbound spans | path, query and headers, masked; `app.user.id` |
| Partner calls, logs and spans | the same as inbound requests, whatever the partner answers, and XML, HTML and other text as well; a call that gets no answer is a warning with its cause. The text of sttp's errors is masked too, and the app still gets the whole answer from their `body` |
| Task payloads, on `scheduler.execute` spans and `/admin/jobs` | the payload as JSON, without the task's `maskedFields` |
| Outbox and event bus payloads, on the span of the delivery and of the publisher | the payload as JSON |
| Bodies, task, outbox and event bus payloads that can't be read | the path and the reason, as in `at .amount: Int`; for a masked field, the reason without the value |
| SQL values, in errors and on spans | every bound value; `?` for a column marked `.redacted` |
| The line for a sent mail | the task id and a fingerprint of each address |

`Masking` in `utils/observability` holds the lists and the functions. It works by name, as `email`, `userEmail` and `email_address` are all `email`, and it also masks anything that looks like an email address inside other text, but not the id of a Java object, such as `Order@1b2c3d4`. In a partner's answer that is not JSON it finds names in `<name>…</name>`, `name=…`, `name => …` and `"name": …`. In a string inside JSON, a header, an error text or a request log line it finds them only in `name=…` and `"name": …`, so that a message such as `invalid token: expired` stays readable. A body in a binary format, or one with control characters under a type that isn't known to be text, shows only its type.

An empty value stays as it is, so that a missing email looks missing: `null`, `None`, `""`, `[]` and `{}`. It reads `REDACTED` in a query, in a form, and in a request or response body that is broken or too long to log whole.

## Adding a field

- **A secret under a new name:** add the name to `Masking.secret`. It is then masked in bodies, headers, URLs, task payloads and partner calls, whatever the settings. The list starts with the `SensitiveNames` of http4s-stir: `password`, `token`, `secret`, `key`, `session`, `signature` and the like, and any word that ends in `token`, `secret` or `password`.
- **A field with personal data under a new name:** add the name to `Masking.personal`. It is then masked in the same places, unless the setting below shows it.
- **A field that is masked by mistake:** add its name to `Masking.shown`. `flagKey` is there because the secret names include `key`.
- **A task payload with a field that is private only there:** `TaskDescriptor[A]("send-mail", maskedFields = Set("subject", "body"))`. These stay masked in development too, since a mail body can hold a reset link.
- **A column:** `.redacted` on its codec, before `.opt`: `column("email", text.as[EmailAddress].redacted.opt)`. `MaskedColumnsSpec` fails when a column whose name is on the lists lacks it. A column with a name that says nothing, such as `metadata`, needs the mark as well, and no check can tell. That goes for every JSON column that can hold a secret or personal data: names inside a SQL value are not looked at. When its content helps with debugging, put it on a span through `Masking.payload`, as the outbox does.
- **A value bound by hand:** use the column, `${XTable.column.c}`, or write `${text.redacted}`.
- **A hand-written log line:** log ids. When the line has to tell two private values apart, log a `Fingerprint`.

## Seeing personal data in development

`logging.show-personal-data` (`LOG_SHOW_PERSONAL_DATA`) shows personal data in logs, spans and `/admin/jobs`; `.env.sample` turns it on. Secrets stay masked, and so do a task's `maskedFields` and `.redacted` columns, since Skunk can't tell a personal column from a secret one. Outside `dev` the app starts with a warning when the setting is on.

## Leaving contents out

Some data must not be in a log at all, such as health records. `LOG_SHOW_CONTENTS=false` (`logging.show-contents`, on by default) leaves out everything that a user or a partner sent or that a table holds:

- the bodies of requests and responses, `body=<hidden>`, and of partner calls, `body="<hidden, 56 chars>"`
- task, outbox and event bus payloads, on spans and `/admin/jobs`: `<hidden>`
- SQL values, on spans and in the errors of statements that fail while they run: `?`
- the value in the reason why a partner's body or a payload can't be read, which still says where: `at .amount: wrong type, expecting number`

A refused request keeps the `type` of its answer, as in `400 Bad Request … body=<hidden> (rejection:static-validation-failed)`. The switch doesn't change what the client gets.

Methods, URLs, headers, statuses, timings, SQL text, ids on log lines and errors stay, masked as before. It is one switch for all channels, since `LOG_LEVEL=INFO` drops only the log lines: SQL values and payloads are on spans.

Mark the columns that hold such data `.redacted` as well. Skunk ignores the switch when Postgres rejects a statement before it runs, as it does for a text with a NUL character or a parameter that it can't convert (`$1::jsonb`). That error quotes every value of the statement, except those of `.redacted` columns.

What neither covers: URLs and queries, log lines and exceptions you write yourself, and the errors of Postgres and Skunk that quote a row, a key or a value, [listed below](#what-still-gets-through). So validate before you write, and don't leave it to a `NOT NULL` or `CHECK` constraint.

## Finding a person's mails

The user id is on the log lines and spans, so start from it when you have it. Mail lines carry fingerprints: `fp:` and the first 8 hex digits of an HMAC-SHA256 of the recipient as it was passed to `Mailer`, trimmed and in lower case. For a recipient written as `Ann Lee <ann@example.com>` that is the whole text. To find the mails sent to an address from a support ticket, compute it with the deployment's `FINGERPRINT_SECRET` and search for the result:

```bash
printf %s 'ann@example.com' | openssl dgst -sha256 -hmac "$FINGERPRINT_SECRET"
```

## What still gets through

- A secret or a personal field under a name that isn't on its list. A bare `name` isn't: products, flags, tasks and segments use it. Neither is a bare `address`, since `ipAddress` contains it, or `number`: a card sent as `{"card": {"number": "…"}}` is shown, while `cardNumber` is masked.
- Free text that people type. Email addresses inside it are masked; names are not, and neither is an address that the log limit cuts before its `@`.
- Postgres quotes values in its own error texts: the whole row when a `NOT NULL` or `CHECK` constraint rejects it (`Failing row contains (…)`), the value a unique index already has (`Key (email)=(…) already exists`) or a foreign key doesn't find, and a value it can't convert or parse. Skunk puts that text into the exception and onto its span before the app sees it.
- A row that Skunk can't decode: its exception shows the first 15 characters of every column of that row, `.redacted` ones included.
- A secret that text shows without its name in one of those forms: a bare token in a sentence, `<input name="password" value="…">`, XML inside a JSON string, or what follows a comma, or inside a message a space, in an unquoted value.
- A secret in a URL path, or in a URL that is itself a parameter (`?redirect=https%3A%2F%2F…%3Ftoken%3D…`).
- A validation message that quotes the value it rejects. It is sent to the client and logged with the response, so say what is expected instead.
- An exception of your own that quotes a partner's answer in its message. Raise sttp's error as it is, or one with the status and your own words.
- `/admin/jobs` shows a row whose task no longer exists in the code without that task's `maskedFields`; the lists still apply.
- `MAILER_SENDER=log` prints whole mails. It is meant for `dev`.

## Where to look next

- [observability.md](observability.md) — the signals themselves: traces, metrics, logs, and where they go.
- [auth.md](auth.md#credentials-in-logs) — which lines carry a fingerprint of a token.
- [deployment.md](deployment.md#logs-and-traces-hold-users-data) — log levels in production, who may read the logs and how long to keep them.
