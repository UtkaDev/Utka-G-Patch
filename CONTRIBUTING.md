# Contributing

Start from main and follow the [build steps](README.md#build). Keep one change per commit. Include a reversible test, missing-host behavior and evidence for each claimed ROM. Test rollback on a spare device. Keep firmware, signing material, logs and contacts out of patches.

Use semantic versions and increment versionCode for every release. Review the audit and compatibility matrix before tagging vMAJOR.MINOR.PATCH. Sign with the established external key. Never publish a private build.

G-Patch must keep Google Play Services outside its LSPosed scope. Do not reintroduce the Quick Share integration.
