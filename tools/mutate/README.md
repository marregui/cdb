# Do the tests notice?

`mutate.py` breaks the sources on purpose, one small change at a time, and reports which tests fail for each. A change
that no test notices, a mutant that *survived*, shows what the tests do not check. It needs Python 3.13 and what the
build needs.

```sh
python3 tools/mutate/mutate.py tools/mutate/example.toml --work /tmp/cdb-mutants
```

## The mutants file

TOML, one `[[mutant]]` table for each change, with these five keys and no other:

| Key | What it holds |
|---|---|
| `id` | a name of its own: letters, digits, `.`, `_` and `-` |
| `file` | the file to change, from the checkout's root; the module whose tests run is the folder that holds its `src` |
| `find` | the exact text to replace, which must occur once in the file |
| `replace` | the text to put there; empty takes the text out |
| `tests` | the patterns of the tests that should fail, as Gradle's `--tests` takes them |

[`example.toml`](example.toml) has three. Take a mutant out of it, or correct its text, when the code it changes moves
on: `test_mutate.py` checks that each still applies.

## What it does

1. It copies the checkout, uncommitted changes included and `build` folders left out, into the
   `--work` folder. The checkout itself is never written.
2. It runs the tests of all the mutants without a mutant. If one fails, the run ends with its name and exit code 2: a
   test that fails anyway catches nothing.
3. For each mutant it changes the file in the copy, runs the tests, puts the file back and checks its checksum.
4. If tests failed, it runs those once more without the mutant. A test that fails then too is flaky and does not count.
5. It prints a row per mutant and removes the `--work` folder. A run that is interrupted or fails on the way prints the
   rows of the mutants that ended; the `--json` file has them from the moment each one ends.

| Outcome | Meaning |
|---|---|
| `caught` | tests failed, and passed again without the mutant; the row names them |
| `survived` | the tests ran and all passed |
| `flaky` | every test that failed also failed without the mutant; the row names them |
| `no-compile` | the compiler refused the change, so no test is needed for it |
| `timeout` | a run, with the mutant or again without it, did not end within `--timeout` |
| `error` | the mutant could not be tried: its text does not occur once, no test matched, or Gradle failed otherwise |

| Exit code | When |
|---|---|
| 0 | every mutant is `caught` or `no-compile` |
| 1 | one is `survived`, `flaky` or `timeout`, and none is an `error` |
| 2 | one is an `error`, or the command line, the mutants file, the tests without a mutant or the run failed |
| 130 | the run was interrupted, by Ctrl-C or a `SIGTERM` |

## Options

| Option | Default | What it does |
|---|---|---|
| `--work <folder>` | required | where the copies go: outside the checkout, new or empty |
| `--jobs <n>` | 1 | tries `n` mutants at once, each in a copy with its own Gradle run |
| `--timeout <seconds>` | 600 | the longest a Gradle run may take, the one without a mutant included |
| `--json <file>` | | writes the rows to a file as JSON too, anew after each mutant |
| `--gradle <command>` | `./gradlew` | what starts Gradle in the copy; `{copy}` in it stands for the copy's path |
| `--keep` | | leaves the `--work` folder; `logs/` in it holds Gradle's output for each run |
| `--root <folder>` | the checkout of the script | the checkout to copy |

The tests of the tool use a stub in Gradle's place: `python3 -I tools/mutate/test_mutate.py`.
