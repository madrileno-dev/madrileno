# Updating from upstream

Your project started from Madrileno and has changed since: other modules, another package name, no demo. Madrileno has changed too: faults are fixed, checks are added, conventions get better. This is how those changes come over, for the backend and for a web or mobile app made from [`madrileno-frontend`](https://github.com/madrileno-dev/madrileno-frontend) or [`madrileno-mobile`](https://github.com/madrileno-dev/madrileno-mobile).

It takes git and the template's own init script. The init script makes a project from the template twice, as it was when you last looked and as it is now. The difference between the two already has your package name and no demo in it, and git merges it into your files. What to take is for somebody to decide, and an AI assistant can do most of the rest: with the [MCP server](mcp.md) running it reads this page as `madrileno_doc("updating-from-upstream")`.

## What the pin means

`.madrileno-ref` in the root of the backend, and of each app, names the template (`repo=`) and one of its commits (`ref=`). The pin means: **every commit up to this one has been looked at and decided on.** Not that all of it is in.

Skipping a change is a decision too, so the pin moves past it. If it moved only when you adopted everything, the changes you left out would come up again in every update and hide the new ones.

The init scripts write the file. If yours is missing, write it by hand with the commit you started from.

## The loop

### 1. See what is new

Make a clone of the template next to your project. Step 3 changes files in it, so don't use one that you work in, nor the MCP server's.

```bash
git clone https://github.com/madrileno-dev/madrileno ../madrileno-template
git -C ../madrileno-template log --reverse --oneline <the pin's ref>..origin/main
git -C ../madrileno-template show <commit>
```

Read the message as well as the diff: it says what was wrong. An assistant with the MCP server gets the same from `madrileno_changes()` and `madrileno_diff(paths=["src/main/scala/madrileno/auth"], format="patch")`.

### 2. Decide on each commit, and write it down

One row for each commit: what it does, and the decision. A file in your repository or the pull request's description will do. Correct the rows while you work.

- **Take** fixes, checks, and better ways to do what you do too.
- **Leave out** what you don't have, and what you do differently on purpose. Name the part and the reason.

### 3. Merge

In the clone, make a commit of each of the two versions, the second on top of the first. Run the init script with what you gave it when you started your project:

```bash
cd ../madrileno-template
render() {
  git switch --quiet --detach --discard-changes "$1" &&
    ./scripts/init-project.scala wine-cellar --package winecellar --keep-docs >&2 &&
    git add --all && git commit-tree "$(git write-tree)" -m "template at $1" "${@:2}"
}
old=$(render <the pin's ref>)
new=$(render origin/main -p "$old")
git branch --force update "$new"
sbt --client shutdown
```

Leave out `--keep-docs` if your project has no `docs/`. For an app the init script is `node scripts/init-project.mjs <name>`, and there is no sbt to shut down. The backend's takes a minute or two for each version, because it formats the result.

Then pick the second commit in your project, on a branch of its own:

```bash
git switch --create template-update
git fetch --no-tags ../madrileno-template update
git -c merge.conflictStyle=zdiff3 cherry-pick FETCH_HEAD
```

If the backend or the app is in a subdirectory of your repository, add `--strategy-option=subtree=<the directory>` to `cherry-pick`.

Files that you never touched merge by themselves, and `.madrileno-ref` moves too. Conflicts come where both sides changed the same lines, so expect them in what you made your own. `git status` lists them:

| | |
| --- | --- |
| `both modified` | the places are marked in the file, with all three versions |
| `deleted by us` | you don't have the file. Find where you do the same thing, if you do, and `git rm` it |
| `deleted by them` | the template deleted it, and you changed it. Keep it with `git add` or delete it with `git rm` |
| `both added` | the template has a new file where you have one |

- **To leave a change out**, take your version of the file: `git checkout HEAD -- <path>`, or `git rm -f <path>` for a new one.
- **`git cherry-pick --abort`** brings everything back to where it was.
- **Read the whole diff**, not only the conflicts: a merge without one can still call something that you named differently.
- **Your rules win** over the template's: `AGENTS.md`, your guides, your source checks. Never loosen a check or a test of yours to make a change fit.
- **A migration that has run is never edited**, also when the template edits its own. Your databases have applied the old version, so Flyway rejects the edited file or never runs the change. Take your version of the file and write the difference as a new migration.

When there is too much for one go, take it in steps: any commit after the pin works in place of `origin/main`, and the next step starts from there.

When the diff isn't enough to decide, `madrileno_module(name, at="origin/main")` and `madrileno_source(path, at="origin/main")` give whole files with your package name.

### 4. Look for the same thing in your own code

The template fixes a fault where it has it. You have more code than the template, and often the same fault in places it doesn't know. So ask for each commit what was wrong, and search for that. When a commit brings a source check, run it on your code and fix what it finds; an exception needs a reason next to it.

### 5. In an app, compare what it does, not the files

An app's components soon differ from the template's on purpose: other looks, other names, other places. Merge `scripts/`, `src/api/`, `src/lib/`, the tests of those and the configuration. For screens and components, take your version where there is a conflict, and port the change by hand from the template's diff.

For each thing that a commit does to a screen, find what stands for it in your app and ask whether it does the same:

- **Keyboard and focus:** where the focus goes when a button leaves the page, a dialog closes or a retry fails
- **What is announced** to a screen reader: an error, a notice, something that loads
- **Contrast**, in light and dark, also pressed, focused and disabled
- **States:** loading, empty, failed, out of date, not allowed
- **Failures** of the session and the API: what is retried, and what the person is told
- **Tools:** versions, lint rules, what `check-agents` and the tests refuse

"We have it already" needs a proof: a test of yours, or the template's test written for your component.

Contracts, icons and `COMPONENTS.md` are never merged. Take your version and generate them again.

### 6. Check, and look at the pin

- Backend: `sbt --client "scalafmtAll; scalafixAll; Test/verifyAll"` and `./scripts/architecture.scala --strict`, and `scala-cli test scripts/<name>.scala` for each script that changed
- An app: the checks in its `AGENTS.md`, after `sync-contracts` if the API changed

`ref=` has to be the last commit you decided on, in full. Move it also when you left everything out. Restart the MCP server afterwards, as it reads the pin when it starts.

## A prompt for an assistant

> This project was made from the madrileno template; `.madrileno-ref` says up to which commit we have looked. Bring it up to date by following `madrileno_doc("updating-from-upstream")`. First list the commits since the pin with a proposed decision and a reason for each, and wait for my answer. Then merge, leave out what I didn't approve, and run the checks.

## When not to port

- **You differ on purpose.** If you replaced the template's approach (another auth provider, another way to persist), its changes there are noise. Leave them out and move the pin.
- **The change is only about the demo**, unless it alters a pattern that you use.
- **You are short of time.** Take the update in steps, and come back for the rest.
