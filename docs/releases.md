# Releases

Every change of the map is in a release: a version number, a git tag and a
[GitHub release](https://github.com/pandasoft-zz/CzechTouristMap/releases) with the list of changes. All of it is made
from the commit messages by [semantic-release](https://semantic-release.gitbook.io/) (ADR 0011).

## Commit messages

Commits and pull request titles follow [Conventional Commits](https://www.conventionalcommits.org/):

```
type(scope): description
```

| Type | Use for | Version | In the release notes |
|---|---|---|---|
| `feat` | something new in the map, the tiles, the viewer or the tools | 0.**x**.0 | New |
| `fix` | a repair of something that was wrong | 0.0.**x** | Fixed |
| `perf` | the same result, faster or smaller | 0.0.**x** | Faster |
| `revert` | a change taken back | 0.0.**x** | Reverted |
| `docs`, `style`, `refactor`, `test`, `build`, `ci`, `chore` | no change for the users of the map | no release | no |

- Usual scopes: `style`, `base`, `routes`, `relief`, `terrain`, `viewer`, `sprite`, `deps`, `release`.
- The type `style` is only for the format of the code. A change of the map style is `feat(style)` or `fix(style)`.
- A change that old clients cannot read (the format of `latest.json`, a removed layer or attribute) has `!`:
  `feat(base)!: rename the layer roads`. It raises the first number.
- Write the description for the readers of the release notes: what they see in the map, not how the code changed.
  Good: `feat(style): white stripes on pedestrian crossings`. Bad: `feat: add CrossingClip`.

The workflow `check.yml` checks the title and all commits of a pull request (`tools/check-commits.mjs`).

One pull request has one change, because a squash merge makes one entry from it. GitHub takes the entry
from the commit if there is only one, otherwise from the title. Use *Rebase and merge* when every commit of a pull
request should have its own entry.

## How a release is made

1. Merge a pull request to `main`.
2. `release.yml` runs semantic-release. If there is a `feat`, `fix`, `perf`, `revert` or a change with `!`, it makes
   the tag `vX.Y.Z` and the GitHub release, and starts *Build and publish maps* for the tag.
3. The map is online when that workflow ends, after about 15 minutes.

Everything is automatic, so look at the map before the merge. *Actions → Release → Run workflow* with `dry_run`
shows the next version and the notes without a release.

The monthly build takes the newest release, so it brings only new map data. Before the first release it takes `main`.

`latest.json` has the version in `release` (docs/publishing.md). `version` there is the time of the build: one
release has several builds, each with newer data.

To go back to an older release: *Actions → Build and publish maps → Run workflow* and its tag in `ref`. The next
build takes the newest release again, so also revert the change on `main`.
