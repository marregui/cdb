# 33. cdb lays out space in its log before small commits need it

| Date | Status | Decided by |
|---|---|---|
| 2026-12-27 | accepted | Miguel |

## 1. Context

A commit of one row over `/write` took 0.36 ms on Linux, of which the force of the log took 0.24 ms. TimescaleDB took
0.15 ms for the whole save. The log grew at each commit, so each force wrote the record and, through the file system's
journal, the file's new length. PostgreSQL fills its log files with zeros before it uses them and forces only the data.
SQLite writes over its log from the start.

Time to make a record of 200 bytes durable, without a database, on ext4:

| The log | Time |
|---|--:|
| grows, opened and closed at each write, `fsync`: cdb before | 0.19 ms |
| grows, held open, `fdatasync` | 0.19 ms |
| space written before, held open, `fdatasync` | 0.06 ms |

## 2. Decision

| Question | Decision |
|---|---|
| What is laid out | 64 KiB of zeros, written and forced together with the commit that runs past the end of the file |
| Which commits do it | those with a log record of at most 8 KiB. A longer one would use the space up in a few commits, and each byte would be written twice |
| How the space is known | by the file's length alone. The next record goes to the end of the last one. The format does not change, and an older cdb reads the log |
| The force of a commit | leaves out the file's modification time |
| Recovery | a tail of zeros is cut without a warning, as every kill leaves one |
| The first commit after an open, or after a cut that failed half way | gives the log a new salt first ([0006](0006-cdb-timed-log-force.md)). With the space, one new commit is enough to put a record cut before in line behind it, should the disk show it again |
| The storage limit and `SHOW STORAGE` | count the records, not the space |
| A checkpoint | cuts the log to its header, as before. The next small commit lays out space again |
| A write of the space that fails | refuses that commit, as a failed write of its record does |

## 3. Consequences

- One client that saves one row at a time, old and new cdb in short turns on Linux in Docker: a save took half the time
  or less in the middle turn, and the new cdb was faster in 38 turns of 40. While other work kept the disk busy, a save
  took 0.6 to 0.9 of the time.
- Requests of 100 rows gain less, requests of 1,000 rows nothing.
- A table with commits in its log takes up to 64 KiB more on the disk until its next checkpoint, which no listing shows.
- A disk that lost the end of a log and returns zeros for it can no longer be told from space. Before, the same loss gave
  a warning.
- On macOS a force takes about 4 ms whatever the file does, so little is gained there.

## 4. Alternatives not taken

| Alternative | Why not |
|---|---|
| Keep the log open, or `fdatasync` alone | measured: no gain while the file grows |
| Keep the space over a checkpoint and write over old records | saves one growth in 256 commits, but recovery could no longer tell old records from damage by the zeros alone |
| Another HTTP server, as the JDK's hands each request from one thread to another | 0.03 to 0.06 ms a request at most, for a change to every HTTP path |
