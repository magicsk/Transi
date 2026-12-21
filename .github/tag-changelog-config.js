// magicsk/tag-changelog-multiline turns every line of every commit message into an entry. A pull request merged with
// GitHub's "Squash and merge" also brings its body: "* type: subject" lines, empty lines, a "---------" separator and
// trailers such as "Co-authored-by: name <email>". So the config collects the entries of every section and writes the
// whole changelog with the last section: body lines go to the sections their type names, and the rest is dropped.

const types = [
  { types: ["feat", "feature"], label: "Features" },
  { types: ["fix", "bugfix"], label: "Bugfixes" },
  { types: ["improvements", "enhancement"], label: "Improvements" },
  { types: ["perf"], label: "Performance Improvements" },
  { types: ["build", "ci"], label: "Build System" },
  { types: ["ref", "refactor"], label: "Refactors" },
  { types: ["doc", "docs"], label: "Documentation Changes" },
  { types: ["test", "tests"], label: "Tests" },
  { types: ["style"], label: "Code Style Changes" },
  { types: ["chore"], label: "Chores" },
  { types: ["other"], label: "Other Changes" },
];

const hiddenTypes = ["ref", "refactor", "doc", "docs", "test", "tests", "style", "chore", "build", "ci"];

// Git trailers: Co-authored-by, Signed-off-by, Reviewed-by and the like.
const trailer = /^[a-z]+(-[a-z]+)*-by$/i;
// A commit listed in a squash-merge body: "* fix: subject" or "- fix(scope): subject".
const bodyLine = /^[*-]\s+([a-z]+)(?:\([^)]*\))?!?:\s*(.+)$/i;

const isHidden = (type) => hiddenTypes.includes(type.toLowerCase()) || trailer.test(type);

// The action asks this for every section before it writes any, so it also counts the sections it will write.
let sectionsToWrite = 0;
let sectionsWritten = 0;
const entries = [];

const excludeTypes = {
  includes(type) {
    if (isHidden(type)) return true;
    sectionsToWrite++;
    return false;
  },
};

function writeChangelog() {
  const fromBody = new Set();
  const sorted = entries.map((commit) => {
    const subject = (commit.subject || "").trim();
    if (commit.type !== "other") return { sha: commit.sha, type: commit.type.toLowerCase(), subject };
    const listed = subject.match(bodyLine);
    if (!listed) return { sha: commit.sha, type: "other", subject };
    fromBody.add(commit.sha);
    return { sha: commit.sha, type: listed[1].toLowerCase(), subject: listed[2].trim(), listed: true };
  });

  const sections = new Map(types.map((t) => [t.label, []]));
  sorted.forEach((entry) => {
    if (!entry.subject || /^-+$/.test(entry.subject) || isHidden(entry.type)) return;
    // A squash merge's title only repeats the commits its body lists.
    if (entry.type === "other" && !entry.listed && fromBody.has(entry.sha)) return;
    const known = types.find((t) => t.types.includes(entry.type));
    const label = known ? known.label : "Other Changes";
    const subject = known ? entry.subject : `${entry.type}: ${entry.subject}`;
    const list = sections.get(label);
    if (!list.includes(subject)) list.push(subject);
  });

  let text = "";
  sections.forEach((subjects, label) => {
    if (!subjects.length) return;
    text += `\n## ${label}\n`;
    subjects.forEach((subject) => {
      text += `- ${subject}\n`;
    });
  });
  return text;
}

module.exports = {
  types,
  excludeTypes,

  renderTypeSection: function (label, commits) {
    entries.push(...commits);
    sectionsWritten++;
    return sectionsWritten < sectionsToWrite ? "" : writeChangelog();
  },

  renderChangelog: function (release, changes) {
    return changes;
  },
};
