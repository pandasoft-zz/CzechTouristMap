# ADR 0011: Releases from Conventional Commits with release-please

- Status: Accepted
- Date: 2027-01-01

## Context

The map was published every month from `main`. A version was only the time of the build. Nobody could see what
changed in the map, and a change went online with the next build without any decision.

## Decision

- Commits and pull request titles follow Conventional Commits. The required check `check` verifies them.
- release-please makes the version, `CHANGELOG.md`, the tag and the GitHub release. It collects the changes in one
  pull request; merging it is the release.
- A release starts the build of the map from its tag. The monthly build uses the newest release.
- `latest.json` gets the field `release`. It is a new optional field, so `schema` stays 1.
- The versions continue from 0.1.0 in `package.json`. Older changes are not in the changelog.

semantic-release was the other option. It releases on every push to `main`. One map build takes 15 minutes and
apps then download the changed files (400 MB for Czechia), so several changes should go out together.

## Consequences

- A change is not online after the merge to `main`. It needs the release pull request.
- New terrain images are `feat(terrain)`, because they change the map.
- GitHub does not start workflows for what `GITHUB_TOKEN` creates. `release.yml` starts `check.yml` and `maps.yml`
  by itself, so no personal access token is needed.
