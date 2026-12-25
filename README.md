# Fabric Modern Forwarding

Single-JAR Fabric server mod for **Modern Forwarding** (`v1`–`v4`).

- **Minecraft:** `1.14.4` – `1.21.11` & `26.1+`
- **Java:** `8+`
- **Dependencies:** Fabric Loader `>= 0.12.0` (no Fabric API required)

---

## Install

1. Enable modern forwarding on your proxy and copy its forwarding secret.
2. Drop `FabricModernForwarding-<version>.jar` into your Fabric server's `mods/` folder.
3. Set `online-mode=false` in `server.properties` (make sure the server port is only reachable from your proxy).
4. Start the server once to generate `config/fabric-modern-forwarding.toml`, then set your forwarding secret using **one** of these options:
   - Environment variable (takes priority): `FORWARDING_SECRET="your-secret"`
   - Inline in config: `secret = "your-secret"`
5. Restart the server.

### Config (`config/fabric-modern-forwarding.toml`)

```toml
enabled = true
secret = ""
disconnect-message = "This server requires you to connect through the proxy."
invalid-secret-message = "Unable to verify player details."
forwarding-version = "auto" # "auto", "1", "2", "3", or "4"
debug-logging = false
```
