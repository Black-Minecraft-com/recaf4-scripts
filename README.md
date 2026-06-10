# Recaf scripts

Java scripts for [Recaf 4.x](https://github.com/Col-E/Recaf). Each file is one script. Recaf scans the scripts folder recursively, so subfolders are fine.

## Install

1. Copy the contents of this repo into your Recaf scripts directory:
   - **Windows:** `%APPDATA%\Recaf\scripts`
   - **Linux:** `~/.config/Recaf/scripts`
   - **macOS:** `~/Library/Application Support/Recaf/scripts`

2. Or clone directly (keeps updates easy):

   ```powershell
   git clone https://github.com/YOUR_USER/recaf-scripts "$env:APPDATA\Recaf\scripts\recaf-scripts"
   ```

3. Restart Recaf if it was already running, then open **Scripting** in the menu.

You can also point GitHub Desktop at `%APPDATA%\Recaf\scripts` and publish from there.

## Usage

1. Open a workspace (JAR/plugin) in Recaf.
2. **Scripting** → pick a script → run.
3. Most scripts log results to the Recaf console; `CompareTwoJars` opens a dialog.

## Scripts

### General

| Script | Description |
|--------|-------------|
| [CompareTwoJars.java](general/CompareTwoJars.java) | Compare two JAR/ZIP archives (hash + entry diff). Uses open/recent workspaces or a file picker. |
| [DecodeIntShiftStrings.java](general/DecodeIntShiftStrings.java) | Decode obfuscated strings: `int >>> shift` or `new byte[]{...}` → `String` across the workspace. |

### Spigot / Bukkit

| Script | Description |
|--------|-------------|
| [FindDelayedTasks.java](spigot/FindDelayedTasks.java) | List `BukkitScheduler` task calls; highlights delayed tasks (large tick delay). |
| [FindReflectionListLoader.java](spigot/FindReflectionListLoader.java) | Find obfuscated list loaders: `ArrayList` + `toString` + `Class.forName` + line reads. |
| [PatchPremiumPhpUrl.java](spigot/PatchPremiumPhpUrl.java) | Replace `ldc` strings containing `api.spigotmc.org/legacy/premium.php`. Edit `REPLACEMENT` in the script before use. |

## Writing scripts

Minimal template:

```java
// ==Metadata==
// @name My script
// @description What it does
// @version 1.0.0
// @author your-name
// ==/Metadata==

import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;
import software.coley.recaf.services.workspace.WorkspaceManager;

@Dependent
class MyScript {
    @Inject
    MyScript(WorkspaceManager workspaceManager) {}

    void run() {
        // ...
    }
}
```

Recaf docs: https://recaf.coley.software/dev/

## Disclaimer

Use these scripts only on software you are allowed to analyze or modify. `PatchPremiumPhpUrl` is a narrow utility for research and patching your own builds; review and edit the replacement URL before running.

## License

MIT — use and modify freely. No warranty.
