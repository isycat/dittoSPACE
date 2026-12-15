# demo YAML backlog

Fields: `id`, `title`, ... A row after the block's closing fence is not read.

## Tasks
```yaml
- id: IDE-10
  title: 'Tables: compound filters'
  area: ide
  status: in-progress
  owner: 'CSV table view thread (12-15)'
  priority: P1
  roadmap: P2 IDE (code editors)
  difficulty: 4
  model: opus
  deps: IDE-9, IDE-NATIVE-START-c (waits on it)
  files: 'ditto-ide-csv/src/CellFilter.kt, docs/table-view.md'
  spec: 'A filter row with "and", "or" and ''not''.'
  accept: '100 k rows filtered in under 1 s.'
  progress: '12-15: row added.'
- id: IDE-9
  title: Shell scripts module
  area: ide
  status: open
  owner: unassigned
  priority: P1
  difficulty: 3
  model: sonnet
  spec: 'A language module: shfmt formatter told the file's path. This quote breaks the YAML.'
  accept: 'The installed exe formats a file.'
- id: IDE-NATIVE-START-c
  title: Native start step c
  area: ide
  status: in-progress (owner: native start thread 12-11)
  priority: P0
  difficulty: 5
  model: opus
  deps:
    - IDE-9
    - GATE-KLIBS
  commit: 1234567
  landed: 'a2968caca on dev'
- id: IDE-11
  title: Image viewer module
  area: ide
  status: built (541bb48, installed 12-12 20:16 local time)
  owner: 'language modules thread (12-14)'
  owner: 'language modules thread (12-14)'
  priority: P5
  difficulty: x
  model: Opus
  kind: bug
  needs: the owner's go-ahead
  blocked: waits on the host release
  risk: Low. A module of its own.
  built: '541bb48, installed, smoke picture checked'
- id: IDE-12
  title: A row with a status nobody uses
  status: in review
  priority: P2
- id: IDE-10
  title: Duplicate id
  status: open
```

Text after the block.
