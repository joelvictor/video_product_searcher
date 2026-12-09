import type { ModelsTarget, SettingSource, SettingView, SettingsChanges } from "@vps/shared";
import { useEffect, useState } from "react";

import { Combobox } from "@/components/Combobox";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from "@/components/ui/card";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { api } from "@/lib/api";
import { cn } from "@/lib/utils";

/**
 * `options` são os modelos sugeridos na lista suspensa (combobox); o campo continua livre, porque os modelos mudam e
 * variam por região. Com `modelsTarget`, o botão "Buscar modelos" troca a lista pela que o próprio provedor devolve.
 */
type FieldDef = { id: string; label: string; placeholder?: string; help?: string; options?: string[]; modelsTarget?: ModelsTarget };

const groqKey: FieldDef = { id: "groq.api-key", label: "Chave da API (gsk_...)", help: "Em console.groq.com/keys. A mesma chave serve à IA e à busca." };
const groqUrl: FieldDef = { id: "groq.base-url", label: "URL base", placeholder: "https://api.groq.com/openai/v1" };
const alibabaKey: FieldDef = { id: "alibaba.api-key", label: "Chave da API (sk-...)", help: "Em modelstudio.console.alibabacloud.com, Configurações > Chave de API. A chave vale só para a região em que foi criada; chave de outra região dá 401." };
const alibabaUrl: FieldDef = { id: "alibaba.base-url", label: "URL base (região)", placeholder: "https://dashscope-intl.aliyuncs.com/compatible-mode/v1", help: "Cingapura: dashscope-intl.aliyuncs.com. Pequim: dashscope.aliyuncs.com. Ou o endereço do seu workspace (…maas.aliyuncs.com). Vale para a IA e para a busca." };
/** Com `provider`, um seletor escolhe o grupo de campos; sem ele, a seção mostra o grupo `default`. */
type Section = { title: string; description: string; provider?: string; providerLabel?: string; options?: Record<string, string>; groups: Record<string, FieldDef[]> };

const sections: Section[] = [
  {
    title: "IA que analisa o vídeo",
    description: "Lê os quadros (e a fala, quando há) para identificar os produtos.",
    provider: "ai.provider",
    providerLabel: "Provedor",
    options: { gemini: "Google Gemini", deepseek: "DeepSeek (ou compatível)", amd: "AMD Token Lab (DeepSeek-V4.1-Flash)", alibaba: "Alibaba Cloud (Qwen)", groq: "Groq (Qwen com visão)" },
    groups: {
      gemini: [
        { id: "ai.gemini.api-key", label: "Chave da API do Gemini" },
        { id: "ai.gemini.model", label: "Modelo", placeholder: "gemini-2.5-flash" },
      ],
      deepseek: [
        { id: "ai.deepseek.api-key", label: "Chave da API", help: "Em servidor próprio (Ollama, vLLM) a chave pode ficar vazia." },
        { id: "ai.deepseek.base-url", label: "URL base", placeholder: "https://api.deepseek.com", help: "Qualquer API compatível com a da OpenAI: a parte da URL antes de /chat/completions (OpenRouter, Together, Azure, Ollama...)." },
        { id: "ai.deepseek.model", label: "Modelo", placeholder: "deepseek-flash", modelsTarget: "deepseek", help: "Precisa aceitar imagens." },
      ],
      alibaba: [
        alibabaKey,
        alibabaUrl,
        {
          id: "ai.alibaba.model",
          modelsTarget: "alibaba",
          label: "Modelo da análise",
          placeholder: "qwen3-vl-plus",
          help: "Precisa aceitar imagens. O sistema desliga o modo de pensamento, que o modo JSON da Alibaba não aceita.",
          options: ["qwen3-vl-plus", "qwen3.7-plus", "qwen3.8-flash", "qwen3.8-max", "qwen4-max"],
        },
      ],
      groq: [
        groqKey,
        groqUrl,
        {
          id: "ai.groq.model",
          modelsTarget: "groq",
          label: "Modelo da análise",
          placeholder: "qwen/qwen3.8-27b",
          help: "Precisa aceitar imagens. A Groq aceita no máximo 3 imagens por pedido, então o sistema envia os quadros em lotes de 3.",
          options: ["qwen/qwen3.8-27b", "meta-models/muse-spark-open"],
        },
      ],
      amd: [
        { id: "ai.amd.api-key", label: "Chave da API (tl-...)", help: "Em notebooks.amd.com/tokenlab (login do AMD AI Developer Program), Get my API key. Grátis por 30 dias, 20 pedidos por minuto." },
        { id: "ai.amd.base-url", label: "URL base", placeholder: "https://api.tokenlab.amd.com/v1", help: "Para o Token Factory da AMD China (chave rc-), use https://developer.amd.com.cn/radeon/api/v1." },
        { id: "ai.amd.model", label: "Modelo", placeholder: "DeepSeek-V4.1-Flash", modelsTarget: "amd", options: ["DeepSeek-V4.1-Flash", "DeepSeek-V4.1-Flash-1017"], help: "Use o ID do modelo, não o título do cartão. Se der erro de modelo, tente DeepSeek-V4.1-Flash-1017." },
      ],
    },
  },
  {
    title: "Busca nas lojas",
    description: "Acha a página de compra de cada produto nas suas lojas.",
    provider: "search.provider",
    providerLabel: "Provedor",
    options: { serpapi: "SerpAPI (Google e Google Lens)", brave: "Brave Search", deepseek: "DeepSeek (busca na web)", amd: "AMD Token Lab (experimental)", alibaba: "Alibaba Cloud (Qwen com busca na web)", groq: "Groq (gpt-oss, experimental)" },
    groups: {
      serpapi: [{ id: "search.serpapi.key", label: "Chave da SerpAPI" }],
      brave: [{ id: "search.brave.key", label: "Chave do Brave Search" }],
      deepseek: [
        { id: "search.deepseek.api-key", label: "Chave da API", help: "Vazio usa a chave da IA, desde que a URL seja do mesmo servidor." },
        { id: "search.deepseek.base-url", label: "URL base", placeholder: "vazio = a mesma da IA", help: "A busca usa a ferramenta deepseek_web_search, que só existe na API oficial do DeepSeek." },
        { id: "search.deepseek.model", label: "Modelo", placeholder: "vazio = o mesmo da IA" },
      ],
      alibaba: [
        alibabaKey,
        alibabaUrl,
        {
          id: "search.alibaba.model",
          modelsTarget: "alibaba",
          label: "Modelo da busca",
          placeholder: "qwen-plus",
          help: "Use um modelo de texto: modelos multimodais (como o DeepSeek V4.1 e os Qwen 3.5 em diante) dão 400 \"url error\" nesta busca. Cada busca na web é cobrada à parte (US$ 10 por mil em Cingapura).",
          options: ["qwen-plus", "qwen-max", "qwen-flash"],
        },
        {
          id: "search.alibaba.visual-model",
          modelsTarget: "alibaba",
          label: "Modelo da busca por imagem",
          placeholder: "qwen3.5-plus",
          help: "Precisa ser multimodal (aceitar imagem) e ter busca na web. A busca por imagem vai sempre primeiro e só funciona por streaming; o texto é a segunda tentativa.",
          options: ["qwen3.5-plus", "qwen3.6-plus", "qwen3.7-plus", "qwen3.8-flash"],
        },
      ],
      groq: [
        groqKey,
        groqUrl,
        {
          id: "search.groq.model",
          modelsTarget: "groq",
          label: "Modelo da busca",
          placeholder: "openai/gpt-oss-120b",
          help: "Usa a ferramenta browser_search, só dos modelos gpt-oss (texto). A documentação da Groq não mostra o formato das fontes: se o modelo não pesquisar, o aviso do item diz isso. Não há busca por imagem: os itens usam o texto.",
          options: ["openai/gpt-oss-120b", "openai/gpt-oss-20b"],
        },
      ],
      amd: [
        { id: "ai.amd.api-key", label: "Chave da API (tl-...)", help: "É a mesma chave da IA. A documentação da AMD não lista ferramenta de busca na web: se ela não buscar, o aviso do item diz isso. Grátis para teste, 20 pedidos por minuto, então vídeos com muitos produtos ficam lentos." },
        { id: "ai.amd.base-url", label: "URL base", placeholder: "https://api.tokenlab.amd.com/v1" },
        { id: "ai.amd.model", label: "Modelo", placeholder: "DeepSeek-V4.1-Flash", modelsTarget: "amd", options: ["DeepSeek-V4.1-Flash", "DeepSeek-V4.1-Flash-1017"] },
      ],
    },
  },
  {
    title: "API de afiliados da Shopee",
    description:
      "Com o App ID e a senha, a Shopee é buscada direto na API oficial: só entram anúncios ativos e no programa de afiliados, com preço e foto atuais. Sem eles, a Shopee vai pelo provedor de busca acima.",
    groups: {
      default: [
        { id: "shopee.app-id", label: "App ID", help: "Em affiliate.shopee.com.br, menu Open API." },
        { id: "shopee.app-secret", label: "Senha (App Secret)" },
      ],
    },
  },
  {
    title: "API de afiliados da Amazon (Creators API)",
    description:
      "Com o Credential ID e o Secret, a Amazon é buscada direto na API oficial: só entra produto à venda agora, com preço e foto atuais. A tag de afiliado continua em Lojas. Sem eles, a Amazon vai pelo provedor de busca acima.",
    groups: {
      default: [
        { id: "amazon.creators-id", label: "Credential ID", help: "Em Associates Central: Ferramentas > Creators API > Criar aplicativo. Só o dono da conta Associados cria; a conta precisa ter vendas qualificadas recentes." },
        { id: "amazon.creators-secret", label: "Credential Secret", help: "A Amazon mostra o Secret uma única vez, ao criar a credencial." },
      ],
    },
  },
];

const sourceLabel: Record<SettingSource, string> = { PANEL: "definido aqui", ENV: "padrão ou .env", NONE: "não definido" };

/** Escolha do provedor e das chaves de IA e busca, sem mexer no .env. As chaves ficam cifradas e nunca voltam para a tela. */
export function SettingsPage() {
  const [settings, setSettings] = useState<Record<string, SettingView> | null>(null);
  const [draft, setDraft] = useState<SettingsChanges>({});
  const [error, setError] = useState<string | null>(null);
  const [message, setMessage] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const load = (list: SettingView[]) => setSettings(Object.fromEntries(list.map((s) => [s.id, s])));

  useEffect(() => {
    api.settings().then(load).catch((e: Error) => setError(e.message));
  }, []);

  if (!settings) return <p className={cn("mx-auto max-w-3xl", error ? "text-destructive" : "text-muted-foreground")}>{error ?? "Carregando…"}</p>;

  const set = (id: string, value: string | null) =>
    setDraft((d) => {
      const next = { ...d, [id]: value };
      // chave em branco significa "manter a atual", não "apagar": só vai para a API o que foi digitado
      if (value === "" && settings[id]?.secret) delete next[id];
      return next;
    });
  const dirty = Object.keys(draft).length > 0;

  const save = async () => {
    setBusy(true);
    setError(null);
    setMessage(null);
    try {
      load(await api.saveSettings(draft));
      setDraft({});
      setMessage("Configurações salvas. Valem a partir da próxima busca.");
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="mx-auto grid max-w-3xl gap-4">
      <div>
        <h1 className="font-display text-2xl font-semibold tracking-[-0.04em]">Configurações</h1>
        <p className="text-sm text-muted-foreground">
          Escolha qual provedor e qual chave usar. O que for salvo aqui vale no lugar do <code>.env</code>; remover volta ao valor do ambiente.
        </p>
      </div>

      {sections.map((section) => {
        const provider = section.provider;
        const options = section.options ?? {};
        const chosen = provider ? (draft[provider] ?? settings[provider]?.value ?? Object.keys(options)[0]) : "default";
        return (
          <Card key={section.title}>
            <CardHeader>
              <CardTitle>{section.title}</CardTitle>
              <CardDescription>{section.description}</CardDescription>
            </CardHeader>
            <CardContent className="grid gap-4">
              {provider && (
                <div className="grid gap-1.5">
                  <Label htmlFor={provider}>{section.providerLabel}</Label>
                  <select
                    id={provider}
                    value={chosen}
                    onChange={(e) => set(provider, e.target.value)}
                    className="h-9 w-full rounded-xl border bg-card px-3 text-sm shadow-xs outline-none focus-visible:ring-[3px] focus-visible:ring-ring/50"
                  >
                    {Object.entries(options).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
                  </select>
                </div>
              )}
              {section.groups[chosen]?.map((f) => (
                <SettingField key={f.id} def={f} setting={settings[f.id]} draft={draft[f.id]} onChange={(v) => set(f.id, v)} />
              ))}
            </CardContent>
          </Card>
        );
      })}

      {error && <p className="text-sm text-destructive" role="alert">{error}</p>}
      <div className="flex flex-wrap items-center gap-3">
        <Button onClick={save} disabled={busy || !dirty}>Salvar</Button>
        {dirty && <Button variant="ghost" onClick={() => setDraft({})} disabled={busy}>Descartar</Button>}
        {message && <span className="text-sm text-muted-foreground">{message}</span>}
      </div>
    </div>
  );
}

function SettingField({ def, setting, draft, onChange }: { def: FieldDef; setting: SettingView; draft: string | null | undefined; onChange: (v: string | null) => void }) {
  const removing = draft === null;
  const typed = typeof draft === "string" ? draft : null;
  const shown = typed ?? (setting.secret ? "" : (setting.value ?? ""));
  const canRemove = setting.source === "PANEL" && !removing;
  const [fetched, setFetched] = useState<string[] | null>(null);
  const [loadingModels, setLoadingModels] = useState(false);
  const [modelsError, setModelsError] = useState<string | null>(null);
  const models = fetched ?? def.options ?? [];
  // campo de modelo: lista suspensa com sugestões (ou a lista do provedor), sem perder a digitação livre
  const isModel = Boolean(def.options || def.modelsTarget);

  // usa a chave e o endereço já salvos: o servidor lê do cofre, a chave nunca passa pela tela
  const fetchModels = async () => {
    setLoadingModels(true);
    setModelsError(null);
    try {
      setFetched(await api.providerModels(def.modelsTarget!));
    } catch (e) {
      setModelsError((e as Error).message);
    } finally {
      setLoadingModels(false);
    }
  };

  return (
    <div className="grid gap-1.5">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <Label htmlFor={def.id}>{def.label}</Label>
        <Badge tone={setting.configured ? "brand" : "saffron"}>
          {removing ? "volta ao ambiente ao salvar" : `${setting.configured ? (setting.secret ? `${setting.hint} · ` : "") : ""}${sourceLabel[setting.source]}`}
        </Badge>
      </div>
      <div className="flex gap-2">
        {isModel ? (
          <Combobox id={def.id} value={removing ? "" : shown} onChange={onChange} options={models} placeholder={def.placeholder} disabled={removing} />
        ) : (
          <Input
            id={def.id}
            type={setting.secret ? "password" : "text"}
            autoComplete="off"
            spellCheck={false}
            disabled={removing}
            value={removing ? "" : shown}
            placeholder={setting.secret ? (setting.configured ? "Deixe vazio para manter a atual" : "Cole a chave") : def.placeholder}
            onChange={(e) => onChange(e.target.value)}
          />
        )}
        {canRemove && <Button type="button" variant="outline" size="sm" onClick={() => onChange(null)}>Remover</Button>}
        {removing && <Button type="button" variant="outline" size="sm" onClick={() => onChange(typed ?? "")}>Desfazer</Button>}
      </div>
      {def.modelsTarget && (
        <div className="flex flex-wrap items-center gap-2">
          <Button type="button" variant="outline" size="sm" disabled={loadingModels} onClick={fetchModels}>
            {loadingModels ? "Buscando…" : "Buscar modelos no provedor"}
          </Button>
          {modelsError && <span className="text-xs text-destructive" role="alert">{modelsError}</span>}
          {fetched && !modelsError && <span className="text-xs text-muted-foreground">{fetched.length} modelos recebidos do provedor.</span>}
        </div>
      )}
      {def.help && <p className="text-xs text-muted-foreground">{def.help}</p>}
    </div>
  );
}
