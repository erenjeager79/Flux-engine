# One permanent signature for Flux

Android installs an update only if it has the same signature as the installed app. Until this is set up, every GitHub build of Flux has a different temporary signature, so each update requires removing the old app. **Removing Flux deletes its private unfinished downloads.**

You need to do this only once. It takes a computer with Java (`keytool`) installed.

1. Create the key. Choose a strong password when asked, and use the same one for both questions if it asks twice:

   ```
   keytool -genkeypair -v -storetype PKCS12 -keystore flux-signing.p12 -alias flux -keyalg RSA -keysize 4096 -validity 10000
   ```

2. Convert the file to text:

   - Linux: `base64 -w0 flux-signing.p12 > flux-signing.txt`
   - Mac: `base64 -i flux-signing.p12 -o flux-signing.txt`
   - Windows PowerShell: `[Convert]::ToBase64String([IO.File]::ReadAllBytes("flux-signing.p12")) | Set-Content flux-signing.txt`

3. On GitHub, open the repository, then **Settings → Secrets and variables → Actions → New repository secret**. Add these three:

   | Name | Value |
   |---|---|
   | `FLUX_KEYSTORE_BASE64` | The contents of `flux-signing.txt` |
   | `FLUX_KEYSTORE_PASSWORD` | Your password |
   | `FLUX_KEY_ALIAS` | `flux` |

4. Keep `flux-signing.p12` and the password in two safe places. If you lose them, installed copies of Flux can no longer be updated. Delete `flux-signing.txt`.
5. Never put these files in the repository, and never send them in a chat.
6. Run the build again. The first build with the new key still requires removing the old app once. Later builds install over it.

To check a build, compare the "certificate SHA-256 digest" in `signature.txt` inside two `FLUX-APK` downloads. They must match.

Anyone who can change the build workflow in this repository can use the key, so give write access only to people you trust.
