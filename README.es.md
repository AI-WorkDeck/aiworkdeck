<p align="center">
  <a href="https://workdeck.ai/en">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/banner-en-dark.webp">
      <img src=".github/assets/readme/banner-en-light.webp" alt="AI WorkDeck — el IDE para abogados. Limpia el desorden. Vuelve al derecho." width="100%">
    </picture>
  </a>
</p>

<p align="center">
  Los programadores han tenido su IDE durante mucho tiempo: archivos, edición, búsqueda, versiones e IA en una ventana.<br>
  <strong>AI WorkDeck lleva esa infraestructura al trabajo legal y denso en documentos</strong> — organizado por asunto, cada conclusión con fuente, cada edición de IA entregada como cambios rastreados nativos de Word, y manejable desde Claude Code, Grok Build (antes Cursor) o Codex por MCP local.
</p>

<p align="center">
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/releases/latest"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-download-en-dark.png"><img src=".github/assets/readme/btn-download-en-light.png" alt="Descargar para escritorio" height="44"></picture></a>&nbsp;
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/stargazers"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-star-en-dark.png"><img src=".github/assets/readme/btn-star-en-light.png" alt="Star en GitHub" height="44"></picture></a>&nbsp;
  <a href="https://workdeck.ai/web?lang=en"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-try-en-dark.png"><img src=".github/assets/readme/btn-try-en-light.png" alt="Pruébalo en tu navegador" height="44"></picture></a>
</p>

<p align="center">
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/releases/latest"><img src="https://img.shields.io/github/v/release/AI-WorkDeck/aiworkdeck?cacheSeconds=3600" alt="Última versión"></a>
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/actions/workflows/ci.yml"><img src="https://github.com/AI-WorkDeck/aiworkdeck/actions/workflows/ci.yml/badge.svg" alt="Estado CI"></a>
  <a href="legal/LICENSE"><img src="https://img.shields.io/badge/license-AGPL--3.0--or--later-blue" alt="AGPL-3.0-or-later"></a>
  <br>
  <sub>Edición comunitaria gratuita · Windows / macOS · <a href="#try-it">Demo local: inicio de sesión automático, sin clave de modelo</a> · <a href="README.md">English</a> · <strong>Español</strong></sub>
</p>

<p align="center">
  <a href="https://youtu.be/pr59V43kZFE"><img src=".github/assets/readme/hero-mcp-redline-en.webp" alt="Capturas reales, sin maquetas: Claude Code propone ediciones a un acuerdo de suministro por MCP, AI WorkDeck muestra la propuesta para revisión, y tras Accept el mismo .docx se abre en Microsoft Word con un cambio rastreado firmado Claude Code · MCP." width="100%"></a>
  <br><sub>Capturas reales: Claude Code → AI WorkDeck → Microsoft Word. ▶ <a href="https://youtu.be/pr59V43kZFE">demo de 45 segundos</a> · <a href="https://workdeck.ai/api/video?id=promo-en">película de 2 minutos</a>. El asunto es ficticio.</sub>
</p>

<a id="quickstart"></a>

## Inicio rápido: Claude Code → redlines en Word

1. Instala la [app de escritorio](https://github.com/AI-WorkDeck/aiworkdeck/releases/latest) (macOS / Windows) y abre una carpeta de asunto con tus `.docx`, o usa la disputa de suministro ficticia en [`demo/seed/en`](demo/seed/en).
2. En **Settings → External Tool Connections (MCP)**, pulsa **Turn on** bajo **Local MCP service** y copia el token (`awdm_...`) de inmediato: se muestra una sola vez, dentro de los bloques de configuración listos.
3. Conecta Claude Code:

```bash
claude mcp add aiworkdeck -e AWD_MCP_TOKEN=awdm_... -e AWD_MCP_URL=http://127.0.0.1:5269/mcp -- npx -y @aiworkdeck/mcp-stdio-bridge@0.1.2
```

En Windows, Claude Code puede necesitar `cmd /c` delante de `npx` (`-- cmd /c npx -y @aiworkdeck/mcp-stdio-bridge@0.1.2`). También puedes pegar el comando de Claude Code que aparece en Settings.

Medido con v0.95.0 (app Windows, Claude Code en un Mac): la primera respuesta llegó en unos 12 segundos, incluido la primera descarga de `npx`. Luego pega un prompt:

| Prompt | Qué pasa |
|---|---|
| `List my AI WorkDeck projects and the Word files in each.` | Lee tus asuntos. Nada cambia. |
| `Search my Supply Dispute project for "liquidated damages" and quote each hit with its file name.` | Busca en todo el asunto y cita cada acierto con su archivo. |
| `Read 01-Supply-Agreement.docx and summarise the delivery and payment terms in five bullets.` | Lee un documento y lo resume. |
| `Read 04-Correspondence.docx and list every deadline or notice period it mentions, with the date and who has to act.` | Saca fechas y deberes de las cartas. |
| `Compare clauses 3.2 and 8.2 of 01-Supply-Agreement.docx with 02-Amendment-No-1.docx and propose minimal tracked changes in AI WorkDeck, with a reason for each edit.` | Propone redlines. Esperan en AI WorkDeck tu Accept o Reject. |
| `In 01-Supply-Agreement.docx, propose a tracked change that adds one sentence to Article 7 so that confidentiality survives termination for three years.` | Redacta una cláusula como inserción rastreada. |
| `Check 01-Supply-Agreement.docx for defined terms that are used inconsistently and propose tracked-change fixes, one reason per edit. If there are none, say so and change nothing.` | Revisa términos definidos; no cambia nada cuando son consistentes. |

Cada prompt anterior se ejecutó en Claude Code contra el asunto demo en 0.95.0. El agente solo propone. Una propuesta se muestra como insignia en el archivo y una barra arriba del documento abierto; el archivo cambia solo cuando pulsas **Accept and apply as tracked changes**. Word muestra luego cada edición como cambio rastreado firmado `Claude Code · MCP`.

Cada propuesta queda ligada a la versión del archivo contra la que se hizo. Tras aceptar una, una propuesta más antigua del mismo archivo se muestra como **Outdated** y solo puede rechazarse; pide otra para una nueva.

## Por qué un IDE

**La caja de chat de IA es la línea de comandos de la era de la IA.** Un asunto grande significa cientos de documentos, meses de trabajo y varias personas. Los abogados, como los programadores, trabajan en texto — pilas de archivos, borrador tras borrador, citas que verificar por todas partes. Merecen su propia infraestructura también.

| Caja de chat | AI WorkDeck |
|---|---|
| Empezar de cero cada vez | El contexto vive con el asunto |
| Pegar los materiales uno a uno | La IA lee el expediente y edita los documentos |
| Copiar las respuestas de vuelta, trozo a trozo | Cada paso deja registro |

¿Solo una pregunta rápida? Cambia a modo chat. Para la argumentación larga, lee [nuestra tesis →](WHY.md)

## Qué hace

<table>
  <tr>
    <td width="50%" valign="top">
      <img src="docs/images/demo/1-redline-pending.png" alt="Ediciones de IA mostradas como cambios rastreados nativos de Word en un acuerdo de suministro en inglés, cada una con botones Accept y Reject">
      <p><strong>La IA escribe cambios rastreados nativos.</strong> Las ediciones se hacen dentro de un editor LibreOffice WASM embebido y se escriben como redlines <code>w:ins</code> / <code>w:del</code> precisas y reales — nunca sobrescribiendo el archivo en silencio.</p>
    </td>
    <td width="50%" valign="top">
      <img src="docs/images/demo/2-evidence-sources.png" alt="Panel Review Sources enlazando conclusiones de un informe de riesgo de incumplimiento directamente a pasajes de los documentos del caso">
      <p><strong>Cada conclusión queda anclada a su fuente.</strong> Pulsa una cita para llegar al pasaje que la apoya; los anclajes modificados u huérfanos se marcan automáticamente.</p>
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <img src="docs/images/demo/5-merge-compare.png" alt="Línea de tiempo de versiones respaldada por Git a la izquierda y comparación de contratos a nivel de cláusula en el editor">
      <p><strong>Historial respaldado por Git y comparación de documentos.</strong> Ramifica un acuerdo, inspecciona diferencias a nivel de cláusula y fusiona versiones con procedencia a nivel de párrafo en vez de <code>Final_v7_FINAL.docx</code>.</p>
    </td>
    <td width="50%" valign="top">
      <img src=".github/assets/readme/feature-market.webp" alt="Mercado dentro de la app listando Skills, plugins y servidores MCP">
      <p><strong>Se extiende con Skills, plugins y captura de campo.</strong> Instala paneles web aislados, herramientas Java y Skills con un clic — o empareja el compañero iOS para archivar fotos y grabaciones del sitio por fecha. Los listados de pago dan a los autores el 70% de la venta como Créditos (<a href="https://workdeck.ai/en/legal/terms#marketplace">Términos de servicio, sección 6</a>).</p>
    </td>
  </tr>
</table>

<sub>Todas las capturas usan asuntos demo ficticios. La interfaz se entrega en 20 idiomas.</sub>

## Cómo funciona la conexión MCP

AI WorkDeck ejecuta un servidor [Model Context Protocol](https://modelcontextprotocol.io) solo de loopback (`http://127.0.0.1:5269/mcp`). Tu agente lee el asunto y **propone** ediciones `.docx`; nunca escribe el archivo él mismo.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/mcp-flow-dark.svg">
    <img src=".github/assets/readme/mcp-flow-light.svg" alt="Ejecución local de documentos MCP: clientes MCP proponen revisiones estructuradas a AI WorkDeck, que valida coincidencias únicas y encola ediciones para Accept/Reject humano como cambios rastreados nativos de Word." width="100%">
  </picture>
</p>

Los clientes que hablan HTTP pueden saltarse el puente: `claude mcp add --transport http aiworkdeck http://127.0.0.1:5269/mcp --header "Authorization: Bearer ***"`. Las configuraciones de Grok Build (antes Cursor), Codex, Windsurf, Zed, Cline y Claude Desktop están en la [guía del servidor MCP →](docs/mcp-server.md)

## Tutoriales en vídeo

Dos minutos, una tarea — 19 episodios cortos en el [sitio web](https://workdeck.ai/en/videos). Los tutoriales están en chino por ahora.

## Pruébalo

**Demo local autenticada (sin clave de modelo ni inicio de sesión manual).** Con Docker en marcha, JDK 21, Maven 3, Node 20+ y Chrome/Edge instalados, ejecuta desde un checkout de fuente:

```bash
./scripts/quickstart.sh
```

El comando crea una cuenta demo aislada y abre automáticamente cuatro documentos de caso ficticios en un perfil de navegador dedicado. La demo Docker anónima está retirada; los volúmenes existentes se conservan. Una entrada Docker autenticada está planeada para 0.95.1. Ver [primeros pasos](docs/getting-started.md).

## Licencia y administración

El administrador es **北京公富信息技术有限公司 (BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED)**. La misma entidad opera las ofertas nacional e internacional. La licencia comercial cubre el código del administrador; los componentes de terceros conservan sus propios términos. Ver [AGPL-3.0-or-later](legal/LICENSE), [licencia comercial](legal/COMMERCIAL-LICENSE.md), [componentes de terceros](legal/THIRD-PARTY-COMPONENTS.md) y [marcas](legal/TRADEMARKS.md).