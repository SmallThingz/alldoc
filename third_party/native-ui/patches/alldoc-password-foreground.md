# AllDoc password foreground source patch

This source-only patch applies to the AllDoc-owned Kotlin-UI integration
`50fd5d79d6887e3f1f347b13a5e37f93b6d9a346`, based on published upstream
`dcf301658262091dd76a5fea3118204e42e3d838`. The resulting local UI commit is
`2e19a8ecf049f361ef991e35797caeea10d8fc1a` (single parent `50fd5d79d6887e3f1f347b13a5e37f93b6d9a346`).

It adds an explicit `smallthingz.ui.alldoc.AllDocEditableFields.enablePassword`
opt-in. Android retains masking, transient reveal, editing, caret and selection.
Foreground grain is independent of page texture. Android 9 permits the stock
Material construction cursor; custom or unknown artwork retains native drawing.
The included tests use synthetic passwords and compare native pixel coverage.

Parent and independent source reviews passed. Compilation and physical pixel
qualification are pending. The source bundle and compiled artifacts remain local;
this checkpoint does not publish a dependency repository or a release.
