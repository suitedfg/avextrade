# AvexTrade

A Paper plugin project for the Avex SMP two-player trading system.

## Build

The project targets Java 25 and Paper 26.3. It includes a GitHub Actions workflow at `.github/workflows/build.yml` that builds the plugin on GitHub-hosted runners and uploads the resulting JAR as an artifact.

To use that build path:
1. Create a GitHub repository and upload the contents of this project (the `AvexTrade` folder contents, including `.github`).
2. Open the repository's **Actions** tab and run **Build AvexTrade** (or push to the `main` branch).
3. Open the completed workflow run and download the **AvexTrade** artifact. It contains the JAR from `build/libs/`.
4. Do not install it on the live server until the build succeeds and the plugin has been tested on a backup/test server.

The source project is not itself a compiled JAR.
