/**
 * TanStack Router basepath for a Vite `BASE_URL`. Vite appends a trailing slash (`/` or
 * `/preview/<env>/<port>/`); TanStack Router expects no trailing slash. A non-path base leaves
 * the app at the origin root.
 */
export function routerBasepath(baseUrl: string): string {
  if (!baseUrl.startsWith('/')) return '/'
  const trimmed = baseUrl.replace(/\/+$/, '')
  return trimmed === '' ? '/' : trimmed
}
