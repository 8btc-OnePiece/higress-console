import { AuthConfig, KeyedRoutePredicate, RoutePredicate } from "./route";

export interface AiRoute {
  key?: string;
  name: string;
  version?: string;
  enabled?: boolean;
  domains: string[];
  pathPredicate: RoutePredicate;
  headerPredicates?: KeyedRoutePredicate[];
  urlParamPredicates?: KeyedRoutePredicate[];
  modelPredicates?: RoutePredicate[];
  upstreams: AiUpstream[];
  authConfig?: AuthConfig;
  readonly enterpriseAuthStatus?: 'BOUND' | 'MISSING' | 'INVALID' | 'UNKNOWN';
  fallbackConfig: AiRouteFallbackConfig;
  customConfigs?: Record<string, string>;
}

export interface AiRouteFallbackConfig {
  enabled: boolean;
  upstreams: AiUpstream[];
  fallbackStrategy?: string;
}

export interface AiUpstream {
  provider: string;
  weight?: number;
  modelMapping?: Record<string, string>;
}
