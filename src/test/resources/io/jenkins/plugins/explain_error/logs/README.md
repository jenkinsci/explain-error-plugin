# Logs of real failures

Used by `RealLogsTest` to check that the lines sent to the AI contain the cause of the failure.

`causes.tsv` lists the logs, each with a piece of the line that says why the build failed, and whether the last 100
lines of the log contain it.

## Where they come from

- `cpp/*`, `go/go-test-compile` and `javascript/workspaces-*` were made for this test: the output of the real tools, run
  on small projects with one mistake in each.
- All others are from [LogDx-CI](https://github.com/eyuansu62/LogDx), failed GitHub Actions runs of open source
  projects, licensed under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). They were renamed, and three were
  cut: only lines 900 to 1500 of `go/go-redis`, the last 400 lines of `java/spring-boot-gradle` and the last 500 of
  `python/pandas-pytest` are here. The causes are based on its ground truth.

## Adding a log

Use a log only if its license allows it, and look for tokens, mail addresses and internal host names first.
Keep it short, as plain text, and add a line to `causes.tsv`.
