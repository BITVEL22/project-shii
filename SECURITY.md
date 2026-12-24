# Security Policy

## Reporting a vulnerability

Please do **not** open a public issue for security problems.

Use GitHub's private vulnerability reporting / Security Advisories on
`BITVEL22/project-shii`, or contact **BITVEL22** through GitHub.

## Secrets and deployment hygiene

- Never commit `.env`, API keys, device tokens, admin tokens, private hostnames,
  or server IP addresses.
- Keep the admin listener (`9132`) on loopback, LAN, or Tailscale; never expose it
  through Cloudflare Tunnel or a public reverse proxy.
- Rotate `SHII_DEVICE_TOKEN` from the admin web UI after any suspected leak.
- Public examples use placeholder hosts such as `shii.example.com`.
