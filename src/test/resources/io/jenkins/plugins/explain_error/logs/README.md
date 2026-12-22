# Logs of real failures

Used by `RealLogsTest` to check, for each language, that the lines sent to the AI contain the cause of the failure.

`causes.tsv` lists the logs, each with a piece of the line that says why the build failed.

## Where they come from

- `cpp/cmake-*`, `cpp/ctest`, `go/go-test*` and `javascript/workspaces-*` were made for this test: the output of the
  real tools, run on small projects with one mistake in each.
- All others are from [LogDx-CI](https://github.com/eyuansu62/LogDx), failed GitHub Actions runs of open source
  projects, licensed under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). They were renamed and compressed,
  not edited. The causes are based on its ground truth.

## Adding a log

Use a log only if its license allows it, and look for tokens, mail addresses and internal host names first.
Compress it with `gzip -9` and add a line to `causes.tsv`.
