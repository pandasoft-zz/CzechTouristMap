// Check that commit messages follow Conventional Commits (docs/releases.md).
//
//   git log --format=%s origin/main..HEAD | node tools/check-commits.mjs
//
// Reads one subject per line from the standard input. Exit code 1 if any is wrong.

import fs from 'node:fs';

const TYPES = ['feat', 'fix', 'perf', 'revert', 'docs', 'style', 'refactor', 'test', 'build', 'ci', 'chore'];
const PATTERN = new RegExp(`^(${TYPES.join('|')})(\\([^()]+\\))?!?: \\S.*$`);
// Made by git or GitHub. They are not in main after a squash or a rebase.
const SKIP = /^(Merge (branch|pull request|remote-tracking branch) |fixup! |squash! )/;

const subjects = fs.readFileSync(0, 'utf8').split(/\r?\n/).filter((line) => line !== '');
if (subjects.length === 0) {
  console.error('No commit subjects on the standard input.');
  process.exit(1);
}
const wrong = subjects.filter((s) => !SKIP.test(s) && !PATTERN.test(s));
for (const subject of wrong) {
  console.error(`Not a Conventional Commit: ${subject}`);
}
if (wrong.length > 0) {
  console.error(`\nUse "type(scope): description", for example "feat(style): stripes on crossings".`);
  console.error(`Types: ${TYPES.join(', ')}. See docs/releases.md.`);
  process.exit(1);
}
console.log(`${subjects.length} subjects: ok`);
