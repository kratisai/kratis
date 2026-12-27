export function sanitizeBranchName(name: string, allowTrailingSlash = false): string {
  let sanitized = name
    .replace(/[^a-zA-Z0-9/_.-]/g, '_')
    .replace(/^[-./]+/, '_')
    .replace(/\/{2,}/g, '/')
    .replace(/\/\.+/g, '/_')
    .replace(/\.{2,}/g, '_')
    .replace(/\.lock(?=$|\/)/g, '_lock')

  if (!allowTrailingSlash) {
    sanitized = sanitized.replace(/[/.]*$/, '')
  } else {
    sanitized = sanitized.replace(/\.*$/, '')
  }

  return sanitized
}
