// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
export type Permission = 'file_read' | 'file_write' | 'network' | 'editor' | 'ai' | 'im' | 'notifications' | 'lawfirm' | 'speech' | 'tasks' | 'clipboard' | 'worklog_read' | 'project_create';
export type Dock = 'left' | 'right' | 'bottom';
export interface ViewDeclaration {
  id: string; name: string; entry: string; placement: 'sidebar' | 'workspace'; scope: 'project' | 'global'; defaultDock?: Dock; allowedDocks?: Dock[];
  /** Host entry point (host 0.92+): only on a global workspace view. */
  entryPoint?: 'reviews';
}
export type ConnectionAuth = { type: 'none' | 'bearer' } | {
  type: 'oauth2'; authorizationUrl: string; tokenUrl: string; clientId: string; scopes?: string[];
};
export interface ConnectionDeclaration {
  id: string; label: string; baseUrl: string; auth: ConnectionAuth;
  operations: Record<string, { path: string; method: 'GET' | 'POST' }>;
  billing?: { statusOperation: string; checkoutUrl: string };
}
export interface SettingDeclaration {
  scope?: 'installation' | 'user' | 'project'; key: string; type: 'string' | 'boolean' | 'number' | 'select'; label: string; description?: string; default?: string | boolean | number; options?: string[]; secret?: boolean;
}
export interface FileContribution { id: string; name: string; file: string; genre?: string; description?: string; language?: string }
export type McpInputSchema = McpObjectSchema
  | { type: 'array'; items: McpInputSchema; title?: string; description?: string }
  | { type: 'string'; enum?: string[]; title?: string; description?: string }
  | { type: 'number' | 'integer' | 'boolean'; title?: string; description?: string };
export interface McpObjectSchema {
  type: 'object'; properties?: Record<string, McpInputSchema>; required?: string[]; additionalProperties?: boolean; title?: string; description?: string;
}
export interface McpServerDeclaration {
  id: string; transport: 'streamable-http'; url: string; credentialKey?: string; connectionId?: string;
  tools: { name: string; description: string; inputSchema: McpObjectSchema }[];
}
/** Legacy JAR tool: name is the @Tool method name. */
export interface LegacyToolDeclaration { name: string; description?: string; permissions?: Permission[]; /** false = UI-only JAR tool, hidden from the model and MCP. */ agent?: boolean; [key: string]: unknown }
export type ToolHandler =
  | { type: 'jar' }
  | { type: 'service'; service: string; operation: string }
  | { type: 'connection'; connectionId: string; operation: string }
  /** Phase 4, not yet executable. */
  | { type: 'view'; viewId: string };
/** Declarative Agent tool (spec v2.13, section 20). Non-JAR names must start with `<pluginId with - as _>_`. */
export interface DeclarativeToolDeclaration {
  name: string; description: string; access: 'read' | 'write' | 'destructive';
  inputSchema?: McpObjectSchema; handler?: ToolHandler; permissions?: Permission[];
  mcp?: boolean; confirm?: 'auto' | 'always' | 'never'; keywords?: string[];
  /** false = registered but not offered to the model and never projected to MCP; callable from the plugin UI only. Default true. */
  agent?: boolean;
}
export interface PluginManifest {
  $schema?: string; id: string; name: string; version: string; description?: string; author?: string; homepage?: string; icon?: string;
  minHostVersion?: string; /** Extra hosts beyond desktop and Office/WPS panes; "web" = agent tools also offered on the web workbench. */ hosts?: "web"[]; frontendEntry?: string; permissions?: Permission[]; backendJars?: string[]; skills?: string[]; packs?: string[];
  tools?: (LegacyToolDeclaration | DeclarativeToolDeclaration)[];
  settings?: SettingDeclaration[]; guide?: Record<string, unknown>;
  contributes?: {
    mcpServers?: McpServerDeclaration[];
    /** Omitted: legacy UI. []: no rail, panel or workspace. Otherwise only declared placements. */
    views?: ViewDeclaration[];
    connections?: ConnectionDeclaration[]; templates?: FileContribution[]; styleProfiles?: FileContribution[]; themes?: FileContribution[];
    capabilities?: { id: string; capability: string; kind: 'web' | 'data' | 'process'; entry: string; protocol: string; runtime?: string }[];
    evidenceSources?: { sourceId: string; name: string; description?: string; transport?: 'spi' | 'mcp'; server?: { url: string; tokenSettingKey?: string }; tool?: string }[];
  };
}
