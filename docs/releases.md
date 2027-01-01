# Releases

Every change of the map is in a release: a version number, a git tag, a GitHub release and an entry in
`CHANGELOG.md`. All of it is made from the commit messages by
[release-please](https://github.com/googleapis/release-please) (ADR 0011).

## Commit messages

Commits and pull request titles follow [Conventional Commits](https://www.conventionalcommits.org/):

```
type(scope): description
```

| Type | Use for | Version | In the changelog |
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
- Write the description for the readers of the changelog: what they see in the map, not how the code changed.
  Good: `feat(style): white stripes on pedestrian crossings`. Bad: `feat: add CrossingClip`.

The workflow `check.yml` checks the title and all commits of a pull request (`tools/check-commits.mjs`).

One pull request has one change, because a squash merge makes one changelog entry from it. GitHub takes the entry
from the commit if there is only one, otherwise from the title. Use *Rebase and merge* when every commit of a pull
request should have its own entry.

## How a release is made

1. Merge pull requests to `main`. The workflow `release.yml` keeps one open pull request
   `chore(main): release X.Y.Z` with the new version and the changelog.
2. Merge that pull request when the changes should go to the map. Before that you can edit `CHANGELOG.md` in it,
   but the next push to `main` writes it again.
3. `release.yml` makes the tag `vX.Y.Z` and the GitHub release and starts *Build and publish maps* for the tag.
   The map is online when that workflow ends, after about 15 minutes.

The monthly build takes the newest release, not `main`, so it brings new map data but no change that is not
released. Before the first release it takes `main`.

`latest.json` has the version in `release` (docs/publishing.md). `version` there is the time of the build: one
release has several builds, each with newer data.

To set the version by hand, add this line to the end of a commit message: `Release-As: 1.0.0`.

To go back to an older release: *Actions → Build and publish maps → Run workflow* and its tag in `ref`. The next
monthly build takes the newest release again, so also revert the change on `main` and release it.
