# Lumaframe Server security

## Threat model

| Threat | Example | Measures |
|---|---|---|
| Attack from the internet on an exposed server | scanners, password guessing | attempt limits and temporary blocking, Argon2id, no default password, a recommended reverse proxy with TLS |
| Leaked device token | a stolen TV or phone | tokens bound to a device, revocation from the administration |
| Exceeding permissions | a kids profile sees adult content | permissions are evaluated on the server for every request, including search, "continue watching" and playlists; when unsure, deny |
| Malicious media file | an exploit in a parser | FFmpeg runs as a separate subprocess with a time limit; a current FFmpeg version |
| Path traversal | `../../etc/passwd` in the API, an NFO or a rename template | all paths are normalised and checked against the library roots; the Media manager does not write outside them |
| Data loss when editing a library | a wrong template renames the whole library | a plan with a preview, confirmation, a backup of overwritten files, a log and undo |
| Sensitive data in logs | tokens in URLs | tokens only in headers, redaction in the log, no tokens in query parameters except short-lived signed stream URLs |
| SSRF through add-ons | a forged image URL points into the internal network | add-ons download only from the provider's declared domains; isolated add-ons reach the network only through the runner proxy |

## Accounts and passwords

- Passwords: Argon2id.
- The first administrator is created in the first-run wizard, not from an environment variable with a default password.
- A profile PIN is not a password: it only protects switching profiles within an already authenticated session or device.
- Profiles: the main profile = the account itself; other profiles are always restricted – they must not administer the
  server (not even for an administrator account), change the password, the account PIN or profiles. This is checked on
  the server for every request.
- Switching: from the main profile to a profile without a PIN; from a profile back and between profiles with the
  target's PIN, if set. Failed attempts count like sign-ins (5 per account / 20 per IP in 15 minutes). Without a PIN on
  the main profile, anyone can get back from a restricted profile – the web interface points this out.
- Libraries: an administrator sees everything; libraries are assigned to accounts by the administrator; a profile gets
  only a subset of the account's libraries (the intersection is computed on every request, so removing a library from
  an account also applies to its profiles). A kids profile always has an explicit list of libraries.
- Deleting a profile signs out the devices that were in it.

## Secrets

- API keys of add-ons are stored encrypted with a key in `/config` (a file with permissions 600), never in the log.

## Privacy

- No telemetry.
- Internet sources are called only when downloading metadata into a library or by enabled add-ons. Playback and
  browsing of the local library send nothing out.

## Container

- An unprivileged user; media can be mounted read-only if the Media manager is not used.

## Reporting vulnerabilities

Please report security issues privately to info@klucon.cz, not in public issues.
