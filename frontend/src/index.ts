import { definePlugin } from '@alinha/plugin-sdk'
import { Globe } from 'lucide-react'
import { ExternalSurfacePage } from './pages/ExternalSurfacePage'
import { RESOURCE } from './surface/types'

const PATH = 'integrations/external-surface'
const TITLE = 'Superfície externa'

/**
 * The plugin's frontend entry point. The shell reads this object and mounts the routes and the menu.
 *   area 'client'     → /org/:org/integrations/external-surface (the organization's responsible person activates here)
 *   area 'consultant' → /portfolio/:org/integrations/external-surface (the consultant follows the results)
 * The page and its entries need `external-surface:read`, like the API behind them (alinha#209). Every role of the
 * organization has it, so the analyst still finds the page under «Integrações».
 * An `integrations/<id>` path is listed on the shell's «Integrações» page, not in the side menu.
 */
export default definePlugin({
  id: 'external-surface',
  name: 'External Surface',
  routes: {
    client: [{ path: PATH, handle: { title: TITLE, resource: RESOURCE }, Component: ExternalSurfacePage }],
    consultant: [{ path: PATH, handle: { title: TITLE, resource: RESOURCE }, Component: ExternalSurfacePage }],
  },
  nav: [
    { label: TITLE, path: PATH, area: 'client', icon: Globe, resource: RESOURCE, order: 71 },
    { label: TITLE, path: PATH, area: 'consultant', icon: Globe, resource: RESOURCE, order: 71 },
  ],
})
