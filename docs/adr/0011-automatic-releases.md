# ADR 0011: Automatic releases from Conventional Commits

- Status: Accepted
- Date: 2027-01-02

## Context

The map was published every month from `main`. A version was only the time of the build. Nobody could see what
changed in the map.

## Decision

- Commits and pull request titles follow Conventional Commits. The required check `check` verifies them.
- semantic-release runs after every push to `main`. It makes the version, the tag and the GitHub release with the
  list of changes, and the build of the map starts from the tag. Nobody has to confirm anything.
- The monthly build uses the newest release.
- `latest.json` gets the field `release`. It is a new optional field, so `schema` stays 1.
- The tag `v0.1.0` marks the last commit before the first release. Older changes have no notes.

release-please was tried first. It needs a second pull request for every release, and GitHub waits for a manual
approval of its checks when the pull request is made with `GITHUB_TOKEN`. The other Trasio repositories already
use semantic-release.

## Consequences

- A merge of a `feat` or `fix` puts the change online in about 15 minutes. Check the map before the merge.
- Every release is a new build. Apps download the changed files again (400 MB for Czechia), and only the two newest
  builds are kept in R2. Put changes that belong together into one pull request.
- When several releases come during one build, only the newest one is built after it.
- New terrain images are `feat(terrain)`, because they change the map.
- There is no `CHANGELOG.md` and the version in `package.json` does not change: `main` accepts only pull requests.
