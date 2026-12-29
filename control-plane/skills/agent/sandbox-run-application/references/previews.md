# Preview setup notes

Add one entry for each preview launched with `kratis-share preview`. Keep the instructions current
so a later agent launch can start and verify the application without rediscovering its setup.

```markdown
## <Preview label>

- Port: `<port>`
- Working directory: `<workspace-relative path>`
- Launch command: `<command>`
- Environment variables: `<NAME=value, or none>`
- Test/health check: `<command>`
- Share command: `kratis-share preview --port <port> --label "<Preview label>" --path /`
```

The sandbox stays awake while the preview is active for up to 4 hours. The preview process is not
restarted automatically; the agent owns launch and verification.
