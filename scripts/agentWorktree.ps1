# Run from the primary checkout. All arguments are passed literally to Node.
& node (Join-Path $PSScriptRoot 'agentWorktree.mjs') @args
exit $LASTEXITCODE
