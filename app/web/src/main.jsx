import React, { useEffect, useMemo, useState } from 'react'
import { createRoot } from 'react-dom/client'
import './style.css'

const statusLabels = {
  RECEIVED: 'Recebido', QUOTING: 'Em cotação', AWAITING_APPROVAL: 'Aguardando aprovação',
  APPROVED: 'Aprovado', ORDERED: 'Pedido feito', DELIVERED: 'Entregue', PAID: 'Pago',
}
const statusOrder = Object.keys(statusLabels)
const money = value => new Intl.NumberFormat('pt-BR', { style: 'currency', currency: 'BRL' }).format(Number(value || 0))
const integer = value => new Intl.NumberFormat('pt-BR').format(value)
const date = value => new Intl.DateTimeFormat('pt-BR', { day: '2-digit', month: 'short' }).format(new Date(value))
const Icon = ({ name, size = 20 }) => {
  const paths = {
    grid: <><rect x="3" y="3" width="7" height="7" rx="1"/><rect x="14" y="3" width="7" height="7" rx="1"/><rect x="3" y="14" width="7" height="7" rx="1"/><rect x="14" y="14" width="7" height="7" rx="1"/></>,
    box: <><path d="M3 7 12 3l9 4v10l-9 4-9-4z"/><path d="m3 7 9 4 9-4M12 11v10"/></>,
    chart: <><path d="M4 20V10m6 10V4m6 16v-7m4 7V8"/></>,
    plus: <path d="M12 5v14M5 12h14"/>,
    search: <><circle cx="11" cy="11" r="7"/><path d="m20 20-4-4"/></>,
    arrow: <path d="M5 12h14m-6-6 6 6-6 6"/>,
    refresh: <><path d="M20 7v5h-5M4 17v-5h5"/><path d="M5.5 9A7 7 0 0 1 18 7l2 5M4 12l2 5a7 7 0 0 0 12.5-2"/></>,
    check: <path d="m4 12 5 5L20 6"/>,
    clock: <><circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/></>,
    logout: <><path d="M15 4h3a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2h-3"/><path d="M10 17l5-5-5-5M15 12H4"/></>,
    plug: <><path d="M9 2v6M15 2v6M6 8h12v4a6 6 0 0 1-12 0z"/><path d="M12 18v4"/></>,
    leaf: <><path d="M20 4c-9 0-15 3-15 11a5 5 0 0 0 5 5c8 0 11-6 10-16Z"/><path d="M4 21c3-7 7-10 13-13"/></>,
    edit: <><path d="M4 20h4L19 9l-4-4L4 16z"/><path d="m13.5 6.5 4 4"/></>,
    users: <><circle cx="9" cy="8" r="3.5"/><path d="M2.5 20a6.5 6.5 0 0 1 13 0"/><path d="M16 4.5a3.5 3.5 0 0 1 0 7M18 14a6 6 0 0 1 3.5 6"/></>,
    inbox: <><path d="M3 13h5l2 3h4l2-3h5"/><path d="M5 5h14l2 8v6H3v-6z"/></>,
    file: <><path d="M6 3h8l4 4v14H6z"/><path d="M14 3v4h4M9 12h6M9 16h6"/></>,
  }
  return <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">{paths[name]}</svg>
}

class Unauthorized extends Error {}

async function readJson(url, options) {
  const response = await fetch(url, options)
  if (response.status === 401) throw new Unauthorized('Sessão expirada. Entre novamente.')
  if (response.status === 413) throw new Error('Arquivo acima do limite de envio (100 MB).')
  if (!response.ok) {
    // Only our own handlers answer { error } without Spring's default "status" field.
    const body = await response.json().catch(() => null)
    if (body?.error && body.status === undefined) throw new Error(body.error)
    throw new Error(response.status === 400 ? 'Confira os dados informados.' : 'Não foi possível concluir a operação.')
  }
  return response.json()
}

const roleLabels = { LEITOR: 'Leitor', OPERADOR: 'Operador', ADMIN: 'Administrador' }
// Admin-only screens; other roles land on the dashboard even with the hash in the URL.
const adminViews = { '#integracoes': 'integrations', '#usuarios': 'users' }
function placeFor(hash, role) {
  if (role === 'ADMIN' && adminViews[hash]) return { view: adminViews[hash] }
  // The inbox shows raw WhatsApp messages: same rule as /api/messages, from OPERADOR up.
  if (hash === '#entrada' && role !== 'LEITOR') return { view: 'inbox' }
  if (hash === '#casos') return { view: 'cases' }
  if (hash === '#pendencias') return { view: 'pendencies' }
  if (hash === '#alcadas' && role !== 'LEITOR') return { view: 'approvers' }
  const match = /^#casos\/(\d+)$/.exec(hash)
  if (match) return { view: 'case', caseId: Number(match[1]) }
  return { view: 'dashboard' }
}
const crumbs = { users: ['Configuração', 'Usuários'], integrations: ['Configuração', 'Integrações'], inbox: ['Operação', 'Entrada'], cases: ['Operação', 'Casos'], case: ['Operação', 'Casos'], pendencies: ['Operação', 'Pendências'], approvers: ['Operação', 'Alçadas'] }

const sendJson = method => (url, body) => readJson(url, { method, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) })
const postJson = sendJson('POST')
const putJson = sendJson('PUT')
const categories = ['Insumos', 'Manutenção', 'Pecuária', 'Combustível', 'Outros']
const today = () => new Date().toLocaleDateString('sv-SE')

function Root() {
  const [user, setUser] = useState(undefined)
  useEffect(() => {
    readJson('/api/auth/me').then(setUser).catch(() => setUser(null))
  }, [])
  async function logout() {
    await fetch('/api/auth/logout', { method: 'POST' }).catch(() => {})
    setUser(null)
  }
  if (user === undefined) return <div className="login-page"><p className="login-loading">Carregando...</p></div>
  if (!user) return <Login onLogin={setUser}/>
  return <App user={user} onLogout={logout} onExpired={() => setUser(null)}/>
}

function Login({ onLogin }) {
  const [email, setEmail] = useState('')
  const [code, setCode] = useState('')
  const [step, setStep] = useState('email')
  const [message, setMessage] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)

  async function requestCode(event) {
    event?.preventDefault()
    setBusy(true); setError('')
    try {
      const answer = await postJson('/api/auth/request-code', { email })
      setMessage(answer.message)
      setStep('code')
    } catch (e) { setError(e.message) }
    finally { setBusy(false) }
  }

  async function verify(event) {
    event.preventDefault()
    setBusy(true); setError('')
    try { onLogin(await postJson('/api/auth/verify', { email, code })) }
    catch (e) { setError(e instanceof Unauthorized ? 'Código inválido ou expirado.' : e.message) }
    finally { setBusy(false) }
  }

  return <div className="login-page">
    <div className="modal login-card">
      <div className="brand login-brand"><span className="brand-mark"><Icon name="leaf" size={23}/></span><span>intergado<small>GESTÃO RURAL</small></span></div>
      <div className="eyebrow">ACESSO</div>
      {step === 'email' ? <>
        <h2>Entrar</h2>
        <p>Informe seu e-mail. Enviaremos um código de 6 dígitos para confirmar o acesso.</p>
        <form onSubmit={requestCode}>
          <label>E-mail<input type="email" required maxLength="254" autoComplete="email" autoFocus value={email} onChange={e => setEmail(e.target.value)} placeholder="nome@empresa.com.br"/></label>
          {error && <div className="error" role="alert">{error}</div>}
          <button type="submit" className="primary" disabled={busy}>{busy ? 'Enviando...' : 'Enviar código'}</button>
        </form>
      </> : <>
        <h2>Digite o código</h2>
        <p>{message} Verifique a caixa de entrada de <strong>{email}</strong>.</p>
        <form onSubmit={verify}>
          <label>Código de acesso<input className="login-code" inputMode="numeric" autoComplete="one-time-code" required pattern="\d{6}" maxLength="6" autoFocus value={code} onChange={e => setCode(e.target.value.replace(/\D/g, ''))} placeholder="000000"/></label>
          {error && <div className="error" role="alert">{error}</div>}
          <button type="submit" className="primary" disabled={busy}>{busy ? 'Verificando...' : 'Entrar'}</button>
          <div className="login-links">
            <button type="button" onClick={() => { setStep('email'); setCode(''); setError('') }}>Trocar e-mail</button>
            <button type="button" onClick={() => requestCode()} disabled={busy}>Reenviar código</button>
          </div>
        </form>
      </>}
    </div>
  </div>
}

function App({ user, onLogout, onExpired }) {
  const [purchases, setPurchases] = useState([])
  const [farms, setFarms] = useState([])
  const [overview, setOverview] = useState(null)
  const [error, setError] = useState('')
  const [loading, setLoading] = useState(true)
  const [filter, setFilter] = useState('ALL')
  const [farmFilter, setFarmFilter] = useState('ALL')
  const [search, setSearch] = useState('')
  // null, or { kind: 'purchase' | 'farm', item } where item is undefined for a new record.
  const [editing, setEditing] = useState(null)
  const isAdmin = user.role === 'ADMIN'
  const canEdit = user.role === 'ADMIN' || user.role === 'OPERADOR'
  const [place, setPlace] = useState(() => placeFor(window.location.hash, user.role))
  const view = place.view
  useEffect(() => {
    const sync = () => setPlace(placeFor(window.location.hash, user.role))
    window.addEventListener('hashchange', sync)
    return () => window.removeEventListener('hashchange', sync)
  }, [])

  async function load() {
    try {
      setError('')
      const [items, metrics, farmItems] = await Promise.all([readJson('/api/purchases'), readJson('/api/analytics/overview'), readJson('/api/farms')])
      setPurchases(items)
      setOverview(metrics)
      setFarms(farmItems)
    } catch (e) {
      if (e instanceof Unauthorized) return onExpired()
      setError('Serviços indisponíveis. Verifique o ambiente e tente novamente.')
    }
    finally { setLoading(false) }
  }
  useEffect(() => { load() }, [])
  const visible = useMemo(() => purchases.filter(item =>
    (filter === 'ALL' || item.status === filter) &&
    (farmFilter === 'ALL' || item.farm === farmFilter) &&
    `${item.title} ${item.farm} ${item.supplier || ''}`.toLocaleLowerCase('pt-BR').includes(search.toLocaleLowerCase('pt-BR'))
  ), [purchases, filter, farmFilter, search])
  const purchaseFarms = useMemo(() => [...new Set(purchases.map(item => item.farm))].sort((a, b) => a.localeCompare(b, 'pt-BR')), [purchases])

  async function saved() {
    setEditing(null)
    await load()
  }

  async function changeStatus(id, status) {
    try {
      await readJson(`/api/purchases/${id}/status`, { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ status }) })
      await load()
    } catch (e) { e instanceof Unauthorized ? onExpired() : setError(e.message) }
  }

  const maxDay = Math.max(1, ...(overview?.recentDays || []).map(item => item.count))
  const maxCategory = Math.max(1, ...(overview?.byCategory || []).map(item => Number(item.amount)))
  return <div className="shell">
    <aside className="sidebar">
      <div className="brand"><span className="brand-mark"><Icon name="leaf" size={23}/></span><span>intergado<small>GESTÃO RURAL</small></span></div>
      <div className="sidebar-caption">PAINEL DE CONTROLE</div>
      <nav aria-label="Navegação principal">
        <a className={view === 'dashboard' ? 'nav-active' : ''} href="#visao"><Icon name="grid"/> Visão geral</a>
        <a href="#fazendas"><Icon name="leaf"/> Fazendas</a>
        <a href="#solicitacoes"><Icon name="box"/> Solicitações</a>
        <a href="#indicadores"><Icon name="chart"/> Indicadores</a>
        {canEdit && <a className={view === 'inbox' ? 'nav-active' : ''} href="#entrada"><Icon name="inbox"/> Entrada</a>}
        <a className={view === 'pendencies' ? 'nav-active' : ''} href="#pendencias"><Icon name="clock"/> Pendências</a>
        <a className={view === 'cases' || view === 'case' ? 'nav-active' : ''} href="#casos"><Icon name="file"/> Casos</a>
        {canEdit && <a className={view === 'approvers' ? 'nav-active' : ''} href="#alcadas"><Icon name="check"/> Alçadas</a>}
        {isAdmin && <a className={view === 'integrations' ? 'nav-active' : ''} href="#integracoes"><Icon name="plug"/> Integrações</a>}
        {isAdmin && <a className={view === 'users' ? 'nav-active' : ''} href="#usuarios"><Icon name="users"/> Usuários</a>}
        <a href="/swagger-ui/index.html" target="_blank" rel="noreferrer"><Icon name="box"/> API de cadastros</a>
        <a href="/q/swagger-ui" target="_blank" rel="noreferrer"><Icon name="chart"/> API de indicadores</a>
      </nav>
      <div className="sidebar-bottom"><div className="sidebar-dot"/> Ambiente de demonstração <small>Compras ilustrativas · saldos históricos</small></div>
    </aside>

    {view !== 'dashboard' ? <main className="content"><header className="topbar"><div className="breadcrumbs">{crumbs[view][0]} <span>/</span> {view === 'case' ? <><a href="#casos">Casos</a> <span>/</span> <strong>#{place.caseId}</strong></> : <strong>{crumbs[view][1]}</strong>}</div><div className="topbar-right"><span className="user-email" title={roleLabels[user.role]}>{user.email} · {roleLabels[user.role]}</span><button className="refresh logout" onClick={onLogout} title="Sair" aria-label="Sair"><Icon name="logout" size={17}/></button></div></header><div className="page">{
      view === 'users' ? <Users user={user} onExpired={onExpired}/>
      : view === 'integrations' ? <Integrations onExpired={onExpired}/>
      : view === 'inbox' ? <Inbox onExpired={onExpired}/>
      : view === 'cases' ? <Cases user={user} onExpired={onExpired}/>
      : view === 'pendencies' ? <Pendencies onExpired={onExpired}/>
      : view === 'approvers' ? <Approvers user={user} onExpired={onExpired}/>
      : <CaseDetail key={place.caseId} id={place.caseId} user={user} onExpired={onExpired}/>}</div></main> :
    <main id="visao" className="content">
      <header className="topbar"><div className="breadcrumbs">Operação <span>/</span> Fazendas <span>/</span> <strong>Visão geral</strong></div><div className="topbar-right"><span className="live-dot"/> Compras atualizadas ao abrir <button className="refresh" onClick={load} title="Atualizar dados" aria-label="Atualizar dados"><Icon name="refresh" size={17}/></button><span className="user-email" title={roleLabels[user.role]}>{user.email} · {roleLabels[user.role]}</span><button className="refresh logout" onClick={onLogout} title="Sair" aria-label="Sair"><Icon name="logout" size={17}/></button></div></header>
      <div className="page">
        <div className="page-heading"><div><div className="eyebrow">INTELIGÊNCIA OPERACIONAL</div><h1>Visão das fazendas</h1><p>Consulte o histórico do rebanho por fazenda e acompanhe as compras da aplicação.</p></div>{canEdit && <button className="primary" onClick={() => setEditing({ kind: 'purchase' })}><Icon name="plus" size={19}/> Nova solicitação</button>}</div>
        {error && <div className="error" role="alert">{error} <button onClick={load}>Tentar novamente</button></div>}
        {overview?.demoData && <div className="demo-note">As solicitações de compra são exemplos, não dados importados das planilhas. Bases criadas antes desta atualização podem conter a fazenda ilustrativa “Boa Vista”; esses registros foram preservados.</div>}
        <section id="fazendas" className="farms-section" aria-labelledby="farms-title">
          <div className="farms-heading"><div><div className="eyebrow">CADASTRO DE FAZENDAS</div><h2 id="farms-title">{farms.length} fazendas cadastradas</h2><p>Os quatro registros iniciais mostram saldos históricos das planilhas de 2021.{canEdit ? ' Cadastre novas fazendas e atualize os saldos por aqui.' : ''}</p></div>{canEdit ? <button className="secondary farm-new" onClick={() => setEditing({ kind: 'farm' })}><Icon name="plus" size={16}/> Nova fazenda</button> : <span className="small-tag">Somente leitura</span>}</div>
          <div className="farm-grid">{farms.map(farm => <article className="farm-card" key={farm.id}>
            <div className="farm-card-head"><h3>{farm.name}</h3><span>Data do saldo: {farm.balanceDate.split('-').reverse().join('/')}</span></div>
            <div className="farm-balance"><strong>{integer(farm.herdBalance)}</strong><span>cabeças · saldo registrado</span></div>
            <div className="farm-adepara">Saldo Adepará registrado: <strong>{integer(farm.adeparaBalance)}</strong></div>
            <div className="farm-sources" aria-label={`Fontes de ${farm.name}`}>{farm.sources.split(',').map(source => source.trim()).filter(Boolean).map(source => <span key={source}>{source}</span>)}</div>
            {canEdit && <div className="farm-actions"><button type="button" className="link-button" onClick={() => setEditing({ kind: 'farm', item: farm })} aria-label={`Editar ${farm.name}`}><Icon name="edit" size={14}/> Editar</button></div>}
          </article>)}</div>
          {farms.length === 0 && !loading && <p className="empty">Nenhuma fazenda cadastrada.</p>}
          <p className="farm-source-note">Os quatro saldos iniciais vieram de <code>01_Controle_gado.xlsx</code>, com datas diferentes. A comparação com Adepará precisa de conciliação. Novos valores são inseridos pela tela ou pela API; a importação automática das planilhas ainda não está disponível.</p>
        </section>
        <div className="eyebrow purchase-eyebrow">COMPRAS · DADOS DA APLICAÇÃO</div>
        <section className="metrics" aria-label="Indicadores principais">
          <Metric label="Solicitações" value={overview?.total} detail="Total registrado" icon="box" tone="green" loading={loading}/>
          <Metric label="Em andamento" value={overview?.active} detail="Aguardando conclusão" icon="refresh" tone="blue" loading={loading}/>
          <Metric label="Aguardando aprovação" value={overview?.awaitingApproval} detail="Precisam de decisão" icon="clock" tone="amber" loading={loading}/>
          <Metric label="Valor estimado" value={overview ? money(overview.estimatedAmount) : '—'} detail="Soma dos valores informados" icon="chart" tone="purple" loading={loading}/>
        </section>

        <section id="indicadores" className="insights">
          <div className="panel activity"><div className="panel-head"><div><h2>Atividade recente</h2><p>Solicitações recebidas nos últimos 7 dias</p></div><span className="small-tag">7 dias</span></div><div className="chart-bars">{(overview?.recentDays || []).map(day => <div className="chart-col" key={day.date}><span className="chart-value">{day.count || ''}</span><div className="chart-track"><div style={{height: `${Math.max(day.count ? 13 : 3, day.count / maxDay * 100)}%`}} /></div><span className="chart-label">{new Intl.DateTimeFormat('pt-BR', { weekday: 'short' }).format(new Date(day.date + 'T12:00:00')).replace('.', '')}</span></div>)}</div></div>
          <div className="panel category"><div className="panel-head"><div><h2>Por categoria</h2><p>Valor estimado das solicitações</p></div></div><div className="category-list">{(overview?.byCategory || []).map((group, i) => <div className="category-row" key={group.name}><div className="category-line"><span><i className={`category-dot dot-${i % 4}`}/>{group.name}</span><strong>{money(group.amount)}</strong></div><div className="progress"><span style={{width: `${Number(group.amount) / maxCategory * 100}%`}}/></div></div>)}{overview && !overview.byCategory.length && <p className="empty">Sem dados no período.</p>}</div></div>
        </section>

        <section id="solicitacoes" className="panel requests"><div className="panel-head request-head"><div><h2>Solicitações recentes</h2><p>Compras da aplicação; os exemplos não foram extraídos das planilhas.</p></div><div className="request-controls"><label className="search"><Icon name="search" size={17}/><input placeholder="Buscar solicitação" value={search} onChange={e => setSearch(e.target.value)} aria-label="Buscar solicitação"/></label><select value={farmFilter} onChange={e => setFarmFilter(e.target.value)} aria-label="Filtrar por fazenda"><option value="ALL">Todas as fazendas</option>{purchaseFarms.map(farm => <option key={farm} value={farm}>{farm}</option>)}</select><select value={filter} onChange={e => setFilter(e.target.value)} aria-label="Filtrar por status"><option value="ALL">Todos os status</option>{statusOrder.map(s => <option key={s} value={s}>{statusLabels[s]}</option>)}</select></div></div><div className="table-wrap"><table><thead><tr><th>SOLICITAÇÃO</th><th>FAZENDA</th><th>DATA</th><th>VALOR</th><th>STATUS</th><th>ATUALIZAR</th></tr></thead><tbody>{visible.map(item => <tr key={item.id}><td><span className="item-title">{item.title}</span><span className="item-sub">#{String(item.id).padStart(4, '0')} · {item.category}{item.demo ? ' · Exemplo' : ''}</span></td><td>{item.farm}</td><td>{date(item.requestedAt)}</td><td className="amount">{money(item.amount)}</td><td><span className={`badge badge-${item.status.toLowerCase()}`}>{statusLabels[item.status]}</span></td><td>{canEdit ? <div className="row-actions"><select className="status-select" value={item.status} onChange={e => changeStatus(item.id, e.target.value)} aria-label={`Atualizar status de ${item.title}`}>{statusOrder.map(s => <option key={s} value={s}>{statusLabels[s]}</option>)}</select><button type="button" className="icon-button" onClick={() => setEditing({ kind: 'purchase', item })} title="Editar solicitação" aria-label={`Editar ${item.title}`}><Icon name="edit" size={15}/></button></div> : <span className="muted" title="Seu perfil é somente leitura">—</span>}</td></tr>)}</tbody></table>{!loading && !visible.length && <div className="empty-table">Nenhuma solicitação encontrada.</div>}</div><div className="table-foot">Exibindo {visible.length} de {purchases.length} solicitações <span>Limite de 100 solicitações recentes</span></div></section>
        <footer>Intergado · Gestão rural</footer>
      </div>
    </main>}

    {editing?.kind === 'purchase' && <PurchaseForm purchase={editing.item} farms={farms} onClose={() => setEditing(null)} onSaved={saved} onExpired={onExpired}/>}
    {editing?.kind === 'farm' && <FarmForm farm={editing.item} onClose={() => setEditing(null)} onSaved={saved} onExpired={onExpired}/>}
  </div>
}

function Modal({ eyebrow, title, intro, onClose, children }) {
  useEffect(() => {
    const onKey = e => { if (e.key === 'Escape') onClose() }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [])
  return <div className="modal-backdrop" onMouseDown={e => { if (e.target === e.currentTarget) onClose() }}><div className="modal" role="dialog" aria-modal="true" aria-labelledby="modal-title">
    <button className="close" onClick={onClose} aria-label="Fechar">×</button>
    <div className="eyebrow">{eyebrow}</div><h2 id="modal-title">{title}</h2><p>{intro}</p>
    {children}
  </div></div>
}

// Shared submit logic: the form fields become the JSON body, and errors stay inside the modal.
function useSave(onSaved, onExpired) {
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState('')
  async function save(request) {
    setSaving(true); setError('')
    try { await request(); await onSaved() }
    catch (e) { e instanceof Unauthorized ? onExpired() : setError(e.message) }
    finally { setSaving(false) }
  }
  return { saving, error, save }
}

function PurchaseForm({ purchase, farms, onClose, onSaved, onExpired }) {
  const { saving, error, save } = useSave(onSaved, onExpired)
  const farmNames = farms.map(f => f.name)
  // Old records may point to a farm that is not registered (text link); keep it selectable.
  const farmOptions = purchase && !farmNames.includes(purchase.farm) ? [...farmNames, purchase.farm] : farmNames
  const categoryOptions = purchase && !categories.includes(purchase.category) ? [...categories, purchase.category] : categories
  function submit(event) {
    event.preventDefault()
    const fields = Object.fromEntries(new FormData(event.currentTarget))
    fields.amount = Number(fields.amount)
    fields.supplier = fields.supplier.trim() || null
    save(() => purchase ? putJson(`/api/purchases/${purchase.id}`, fields) : postJson('/api/purchases', fields))
  }
  return <Modal onClose={onClose} eyebrow={purchase ? `SOLICITAÇÃO #${String(purchase.id).padStart(4, '0')}` : 'NOVA ENTRADA'}
    title={purchase ? 'Editar solicitação' : 'Nova solicitação'}
    intro={purchase ? `Status atual: ${statusLabels[purchase.status]}. O status muda pela tabela e não é alterado aqui.` : 'Registre uma necessidade de compra. Ela entrará como “Recebido”.'}>
    <form onSubmit={submit}>
      <label>O que precisa ser comprado?<input name="title" required maxLength="160" autoFocus defaultValue={purchase?.title} placeholder="Ex.: Peças para irrigação"/></label>
      <div className="form-grid">
        <label>Fazenda{farmOptions.length
          ? <select name="farm" required defaultValue={purchase?.farm ?? ''}>{!purchase && <option value="" disabled>Selecione</option>}{farmOptions.map(name => <option key={name} value={name}>{name}{farmNames.includes(name) ? '' : ' (não cadastrada)'}</option>)}</select>
          : <input name="farm" required maxLength="100" defaultValue={purchase?.farm} placeholder="Ex.: Santa Cruz"/>}</label>
        <label>Categoria<select name="category" required defaultValue={purchase?.category ?? categories[0]}>{categoryOptions.map(c => <option key={c}>{c}</option>)}</select></label>
      </div>
      <div className="form-grid">
        <label>Solicitante<input name="requester" required maxLength="100" defaultValue={purchase?.requester} placeholder="Nome ou equipe"/></label>
        <label>Valor estimado (R$)<input name="amount" type="number" min="0" step="0.01" defaultValue={purchase?.amount ?? 0} required/></label>
      </div>
      <label>Fornecedor (opcional)<input name="supplier" maxLength="120" defaultValue={purchase?.supplier ?? ''} placeholder="Ainda não definido"/></label>
      {error && <div className="error" role="alert">{error}</div>}
      <div className="modal-actions"><button type="button" className="secondary" onClick={onClose}>Cancelar</button><button type="submit" className="primary" disabled={saving}>{saving ? 'Salvando...' : purchase ? 'Salvar alterações' : 'Criar solicitação'}</button></div>
    </form>
  </Modal>
}

function FarmForm({ farm, onClose, onSaved, onExpired }) {
  const { saving, error, save } = useSave(onSaved, onExpired)
  const [name, setName] = useState(farm?.name ?? '')
  const renamed = farm && name.trim() && name.trim() !== farm.name
  function submit(event) {
    event.preventDefault()
    const fields = Object.fromEntries(new FormData(event.currentTarget))
    fields.herdBalance = Number(fields.herdBalance)
    fields.adeparaBalance = Number(fields.adeparaBalance)
    fields.sources = fields.sources.split(',').map(s => s.trim()).filter(Boolean).join(', ')
    save(() => farm ? putJson(`/api/farms/${farm.id}`, fields) : postJson('/api/farms', fields))
  }
  return <Modal onClose={onClose} eyebrow={farm ? 'CADASTRO DE FAZENDAS' : 'NOVA FAZENDA'} title={farm ? `Editar ${farm.name}` : 'Nova fazenda'}
    intro="Informe o saldo do rebanho na data indicada. Os valores ficam gravados como foram digitados; não há cálculo a partir de movimentos.">
    <form onSubmit={submit}>
      <label>Nome<input name="name" required maxLength="100" autoFocus value={name} onChange={e => setName(e.target.value)} placeholder="Ex.: Santa Cruz"/>
        {renamed && <small className="field-help">As solicitações de compra ligadas a “{farm.name}” passam para o novo nome.</small>}</label>
      <div className="form-grid">
        <label>Data do saldo<input name="balanceDate" type="date" required defaultValue={farm?.balanceDate ?? today()}/></label>
        <label>Saldo do rebanho (cabeças)<input name="herdBalance" type="number" min="0" step="1" required defaultValue={farm?.herdBalance ?? 0}/></label>
      </div>
      <div className="form-grid">
        <label>Saldo Adepará (cabeças)<input name="adeparaBalance" type="number" min="0" step="1" required defaultValue={farm?.adeparaBalance ?? 0}/></label>
        <label>Fontes (opcional)<input name="sources" maxLength="500" defaultValue={farm?.sources ?? ''} placeholder="Ex.: Controle de gado, Adepará"/>
          <small className="field-help">Separe por vírgulas.</small></label>
      </div>
      {error && <div className="error" role="alert">{error}</div>}
      <div className="modal-actions"><button type="button" className="secondary" onClick={onClose}>Cancelar</button><button type="submit" className="primary" disabled={saving}>{saving ? 'Salvando...' : farm ? 'Salvar alterações' : 'Cadastrar fazenda'}</button></div>
    </form>
  </Modal>
}

const dateTime = value => value ? new Intl.DateTimeFormat('pt-BR', { dateStyle: 'short', timeStyle: 'short' }).format(new Date(value)) : '—'

function Users({ user, onExpired }) {
  const [items, setItems] = useState(null)
  const [roles, setRoles] = useState([])
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')
  const [busy, setBusy] = useState('')
  const [form, setForm] = useState({ email: '', name: '', role: 'LEITOR' })
  const fail = e => e instanceof Unauthorized ? onExpired() : setError(e.message)

  async function load() {
    try {
      setError('')
      const [list, roleList] = await Promise.all([readJson('/api/users'), readJson('/api/users/roles')])
      setItems(list); setRoles(roleList)
    } catch (e) { fail(e) }
  }
  useEffect(() => { load() }, [])

  async function create(event) {
    event.preventDefault()
    setBusy('new'); setError(''); setNotice('')
    try {
      const created = await postJson('/api/users', form)
      setItems(list => [...list, created])
      setForm({ email: '', name: '', role: form.role })
      setNotice(`${created.email} cadastrado. O acesso é pelo código enviado ao e-mail.`)
    } catch (e) { fail(e) }
    finally { setBusy('') }
  }

  async function change(target, changes, message) {
    setBusy(target.email); setError(''); setNotice('')
    try {
      const updated = await readJson(`/api/users/${encodeURIComponent(target.email)}`, { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(changes) })
      setItems(list => list.map(u => u.email === updated.email ? updated : u))
      setNotice(message(updated))
    } catch (e) { fail(e) }
    finally { setBusy('') }
  }

  const active = items?.filter(u => u.active).length ?? 0
  return <>
    <div className="page-heading"><div><div className="eyebrow">CONFIGURAÇÃO</div><h1>Usuários</h1><p>Quem pode entrar no sistema e o que cada um pode fazer. O acesso é sempre pelo código enviado ao e-mail; não há senha.</p></div></div>
    <section className="panel users-roles" aria-label="Perfis de acesso">
      {roles.map(r => <div key={r.key}><strong>{r.label}</strong><span>{r.description}</span></div>)}
    </section>
    <section className="panel">
      <div className="panel-head"><div><h2>Cadastrar usuário</h2><p>O usuário entra com o código enviado ao e-mail cadastrado.</p></div></div>
      <form className="users-form" onSubmit={create}>
        <label>E-mail<input type="email" required maxLength="254" value={form.email} onChange={e => setForm({ ...form, email: e.target.value })} placeholder="nome@empresa.com.br"/></label>
        <label>Nome (opcional)<input maxLength="100" value={form.name} onChange={e => setForm({ ...form, name: e.target.value })}/></label>
        <label>Perfil<select value={form.role} onChange={e => setForm({ ...form, role: e.target.value })}>{roles.map(r => <option key={r.key} value={r.key}>{r.label}</option>)}</select></label>
        <button type="submit" className="primary" disabled={busy === 'new'}><Icon name="plus" size={17}/> {busy === 'new' ? 'Salvando...' : 'Cadastrar'}</button>
      </form>
    </section>
    {error && <div className="error" role="alert">{error} <button onClick={load}>Recarregar</button></div>}
    {notice && <div className="saved users-notice" role="status">{notice}</div>}
    <section className="panel requests">
      <div className="panel-head"><div><h2>{items ? `${items.length} usuário(s), ${active} ativo(s)` : 'Usuários'}</h2><p>Administradores iniciais vêm do <code>AUTH_ADMIN_EMAILS</code> e podem ser desativados aqui por outro administrador. Ninguém altera o próprio perfil, e sempre resta ao menos um administrador ativo.</p></div></div>
      {!items && !error && <p className="empty">Carregando...</p>}
      {items && <div className="table-wrap"><table><thead><tr><th>USUÁRIO</th><th>PERFIL</th><th>SITUAÇÃO</th><th>ÚLTIMO ACESSO</th><th>ALTERADO</th></tr></thead><tbody>
        {items.map(u => { const self = u.email === user.email; return <tr key={u.email} className={u.active ? '' : 'user-inactive'}>
          <td><span className="item-title">{u.name || u.email}{self && ' (você)'}</span><span className="item-sub">{u.name ? `${u.email} · ` : ''}{u.fromEnv ? <span className="source source-env" title="Criado a partir de AUTH_ADMIN_EMAILS">.env</span> : `Cadastrado por ${u.createdBy || '—'}`}</span></td>
          <td><select className="status-select" value={u.role} disabled={self || busy === u.email} title={self ? 'Peça a outro administrador para alterar o seu perfil' : undefined}
            onChange={e => change(u, { role: e.target.value }, x => `${x.email} agora é ${roleLabels[x.role]}.`)} aria-label={`Perfil de ${u.email}`}>
            {roles.map(r => <option key={r.key} value={r.key}>{r.label}</option>)}</select></td>
          <td><span className={`badge ${u.active ? 'badge-paid' : 'badge-inactive'}`}>{u.active ? 'Ativo' : 'Desativado'}</span>
            {!self && <button type="button" className="link-button" disabled={busy === u.email}
              onClick={() => change(u, { active: !u.active }, x => x.active ? `${x.email} pode entrar novamente.` : `${x.email} foi desativado e as sessões dele foram encerradas.`)}>{u.active ? 'Desativar' : 'Reativar'}</button>}</td>
          <td>{dateTime(u.lastLoginAt)}</td>
          <td><span className="item-sub">{dateTime(u.updatedAt || u.createdAt)}{u.updatedBy ? ` · ${u.updatedBy}` : ''}</span></td>
        </tr> })}
      </tbody></table></div>}
    </section>
  </>
}

const caseStatusLabels = { AWAITING_DATA: 'Aguardando dados', AWAITING_DECISION: 'Aguardando decisão', AWAITING_REVIEW: 'Aguardando revisão', REFUSED: 'Recusado', VALIDATED: 'Validado' }
const eventLabels = { EDIT: 'Edição', DELETE: 'Apagada' }
const kindLabels = { IMAGE: 'Imagem', AUDIO: 'Áudio', VIDEO: 'Vídeo', DOCUMENT: 'Documento', STICKER: 'Figurinha', OTHER: 'Arquivo' }
const person = (name, jid) => name || (jid ? jid.split('@')[0] : '—')
// WhatsApp sends no name with edits and deletions; reuse the one the same sender has in the other messages.
const senderNames = list => Object.fromEntries((list || []).filter(m => m.senderName).map(m => [m.sender, m.senderName]))
const isoDate = value => value.split('-').reverse().join('/')
const fieldText = (field, value) => !value ? '—' : field.kind === 'MONEY' ? money(value) : field.kind === 'DATE' ? isoDate(value) : value

function useCaseTypes(onExpired) {
  const [types, setTypes] = useState(null)
  useEffect(() => {
    readJson('/api/cases/types').then(setTypes).catch(e => e instanceof Unauthorized ? onExpired() : setTypes([]))
  }, [])
  return types
}

// Asks the API to queue a failed download again; reload decides what the screen shows next.
function useRetry(reload, fail) {
  const [busy, setBusy] = useState(false)
  async function retry(attachment) {
    setBusy(true)
    try { await postJson(`/api/messages/attachments/${attachment.id}/retry`, {}); await reload() }
    catch (e) { fail(e) }
    finally { setBusy(false) }
  }
  return { retry, busy }
}

function AttachmentLine({ attachment: a, canOpen, onRetry, busy, caseId }) {
  const name = a.fileName || kindLabels[a.kind] || 'Arquivo'
  const elsewhere = (a.sameFileCases || []).filter(ref => ref.id !== caseId)
  return <li className={`attachment attachment-${a.status.toLowerCase()}`}>
    <span className="attachment-kind">{kindLabels[a.kind] || a.kind}</span>
    {a.status === 'AVAILABLE' && canOpen ? <a href={`/api/messages/attachments/${a.id}/file`}>{name}</a> : <span>{name}</span>}
    {a.status === 'PENDING' && <small>aguardando download{a.attempts ? ` · ${a.attempts} tentativa(s) com falha` : ''}</small>}
    {a.status === 'FAILED' && <small className="attachment-error" title={a.error}>falhou: {a.error}</small>}
    {a.status === 'FAILED' && onRetry && <button type="button" className="link-button" disabled={busy} onClick={() => onRetry(a)}>Tentar de novo</button>}
    {elsewhere.length > 0 && <small className="same-file">mesmo arquivo em {elsewhere.map((ref, i) => <span key={ref.id}>{i > 0 && ', '}<a href={`#casos/${ref.id}`}>{ref.code}</a></span>)}</small>}
  </li>
}

function MessageCard({ message: m, names = {}, selected, onSelect, canOpen, onRetry, busy, actions, caseId }) {
  const author = m.sender === m.account ? 'Esta conta (app)' : person(m.senderName || names[m.sender], m.sender)
  return <article className={`message${m.eventType === 'DELETE' ? ' message-deleted' : ''}${selected ? ' message-selected' : ''}`}>
    {onSelect && <input type="checkbox" checked={selected} onChange={onSelect} aria-label={`Selecionar mensagem de ${author}`}/>}
    <div className="message-body">
      <div className="message-head">
        <strong>{author}</strong>
        <span>{m.chatName || m.chatId}</span>
        <span>{dateTime(m.messageAt)}</span>
        {eventLabels[m.eventType] && <span className="badge badge-quoting">{eventLabels[m.eventType]}</span>}
        {m.connector === 'whatsapp_export' && <span className="badge" title="Veio de uma conversa exportada e importada em Integrações">Importada</span>}
        {m.forwarded && <span className="badge">Encaminhada{m.originalAuthor ? ` · autor ${person(null, m.originalAuthor)}` : ''}</span>}
        {actions}
      </div>
      {m.text && <p className="message-text">{m.text}</p>}
      {m.eventType === 'DELETE' && <p className="message-text muted">Apagada no WhatsApp. O conteúdo original continua no registro anterior.</p>}
      {m.attachments.length > 0 && <ul className="attachments">{m.attachments.map(a => <AttachmentLine key={a.id} attachment={a} canOpen={canOpen} onRetry={m.connector === 'whatsapp_export' ? null : onRetry} busy={busy} caseId={caseId}/>)}</ul>}
    </div>
  </article>
}

function Inbox({ onExpired }) {
  const [items, setItems] = useState(null)
  const [selected, setSelected] = useState([])
  const [error, setError] = useState('')
  const [modal, setModal] = useState(null)
  const types = useCaseTypes(onExpired)
  const fail = e => e instanceof Unauthorized ? onExpired() : setError(e.message)
  async function load() {
    try { setError(''); setItems(await readJson('/api/messages?unlinked=true&limit=200')); setSelected([]) }
    catch (e) { fail(e) }
  }
  useEffect(() => { load() }, [])
  const { retry, busy } = useRetry(load, fail)
  const names = useMemo(() => senderNames(items), [items])
  const toggle = id => setSelected(list => list.includes(id) ? list.filter(x => x !== id) : [...list, id])
  const openCase = detail => { window.location.hash = `#casos/${detail.summary.id}` }
  return <>
    <div className="page-heading"><div><div className="eyebrow">OPERAÇÃO</div><h1>Entrada</h1><p>Mensagens das conversas autorizadas que ainda não estão em nenhum caso. Marque as que tratam do mesmo pedido e crie o caso, ou junte-as a um caso aberto.</p></div>
      <div className="heading-actions">
        <button className="secondary" disabled={!selected.length} onClick={() => setModal('link')}>Vincular a caso</button>
        <button className="primary" disabled={!selected.length || !types} onClick={() => setModal('create')}><Icon name="plus" size={17}/> Criar caso</button>
      </div></div>
    {error && <div className="error" role="alert">{error} <button onClick={load}>Tentar novamente</button></div>}
    <section className="panel message-list">
      <div className="panel-head"><div><h2>{items ? `${items.length} mensagem(ns) sem caso` : 'Mensagens'}</h2><p>{selected.length ? `${selected.length} selecionada(s).` : 'Mais recentes primeiro, até 200.'}</p></div>
        <button className="refresh" onClick={load} title="Atualizar" aria-label="Atualizar"><Icon name="refresh" size={17}/></button></div>
      {!items && !error && <p className="empty">Carregando...</p>}
      {items?.length === 0 && <div className="empty-table">Nenhuma mensagem sem caso. Só chegam aqui mensagens das conversas autorizadas para captura.</div>}
      {items?.map(m => <MessageCard key={m.id} message={m} names={names} selected={selected.includes(m.id)} onSelect={() => toggle(m.id)} canOpen onRetry={retry} busy={busy}/>)}
    </section>
    {modal === 'create' && <CaseForm types={types} messageIds={selected} onClose={() => setModal(null)} onSaved={openCase} onExpired={onExpired}/>}
    {modal === 'link' && <LinkToCase messageIds={selected} onClose={() => setModal(null)} onSaved={openCase} onExpired={onExpired}/>}
  </>
}

function CaseForm({ types, detail, messageIds = [], onClose, onSaved, onExpired }) {
  const current = detail?.summary
  const available = types.filter(t => t.available)
  const [type, setType] = useState(current?.type ?? available[0]?.key)
  const definition = types.find(t => t.key === type)
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState('')
  async function submit(event) {
    event.preventDefault()
    const form = new FormData(event.currentTarget)
    const body = {
      fields: Object.fromEntries(definition.fields.map(f => [f.name, form.get(f.name) || ''])),
      reason: form.get('reason') || null,
      assignee: form.get('assignee') || null,
    }
    setSaving(true); setError('')
    try {
      onSaved(current
        ? await putJson(`/api/cases/${current.id}`, { ...body, baseVersion: current.version })
        : await postJson('/api/cases', { ...body, type, messageIds }))
    } catch (e) { e instanceof Unauthorized ? onExpired() : setError(e.message) }
    finally { setSaving(false) }
  }
  function input(field) {
    const value = current?.fields[field.name] ?? ''
    if (field.kind === 'LONG_TEXT') return <textarea name={field.name} rows="3" maxLength={field.max} defaultValue={value}/>
    if (field.kind === 'DATE') return <input name={field.name} type="date" defaultValue={value}/>
    if (field.kind === 'MONEY') return <input name={field.name} inputMode="decimal" placeholder="Ex.: 1.250,00" defaultValue={value.replace('.', ',')}/>
    return <input name={field.name} maxLength={field.max} defaultValue={value}/>
  }
  return <Modal onClose={onClose} eyebrow={current ? `${current.code} · VERSÃO ${current.version}` : 'NOVO CASO'}
    title={current ? 'Corrigir campos' : 'Novo caso'}
    intro={current ? 'A correção cria uma versão nova; as anteriores continuam no histórico.'
      : `Campos em branco ficam como pendência, e o caso pode ser salvo assim.${messageIds.length ? ` ${messageIds.length} mensagem(ns) entram como evidência.` : ''}`}>
    <form onSubmit={submit}>
      {!current && available.length > 1 && <label>Tipo<select value={type} onChange={e => setType(e.target.value)}>{available.map(t => <option key={t.key} value={t.key}>{t.label}</option>)}</select></label>}
      {definition?.fields.map(field => <label key={field.name}>{field.label}{field.required ? '' : ' (opcional)'}{input(field)}
        {field.help && <small className="field-help">{field.help}</small>}</label>)}
      <label>Responsável (opcional)<input name="assignee" type="email" maxLength="254" defaultValue={current?.assignee ?? ''} placeholder="e-mail de um usuário ativo"/></label>
      {current && <label>Motivo da correção<input name="reason" maxLength="500" placeholder="Ex.: valor corrigido conforme o boleto"/>
        <small className="field-help">Obrigatório quando algum campo muda.</small></label>}
      {error && <div className="error" role="alert">{error}</div>}
      <div className="modal-actions"><button type="button" className="secondary" onClick={onClose}>Cancelar</button><button type="submit" className="primary" disabled={saving || !definition}>{saving ? 'Salvando...' : current ? 'Salvar versão' : 'Criar caso'}</button></div>
    </form>
  </Modal>
}

function LinkToCase({ messageIds, onClose, onSaved, onExpired }) {
  const [cases, setCases] = useState(null)
  const [choice, setChoice] = useState('')
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState('')
  const fail = e => e instanceof Unauthorized ? onExpired() : setError(e.message)
  useEffect(() => {
    readJson('/api/cases').then(list => { setCases(list); setChoice(list[0]?.id ?? '') }).catch(fail)
  }, [])
  async function submit(event) {
    event.preventDefault()
    setSaving(true); setError('')
    try { onSaved(await postJson(`/api/cases/${choice}/messages`, { messageIds })) }
    catch (e) { fail(e) }
    finally { setSaving(false) }
  }
  return <Modal onClose={onClose} eyebrow="EVIDÊNCIA" title="Vincular a caso" intro={`${messageIds.length} mensagem(ns) passam a ser evidência do caso escolhido. A versão dos campos não muda.`}>
    <form onSubmit={submit}>
      {!cases && !error && <p className="empty">Carregando casos...</p>}
      {cases?.length === 0 && <p className="empty">Nenhum caso aberto. Use “Criar caso”.</p>}
      {cases?.length > 0 && <label>Caso<select value={choice} onChange={e => setChoice(e.target.value)}>{cases.map(c => <option key={c.id} value={c.id}>{c.code} · {c.fields.description || 'sem descrição'}{c.fields.amount ? ` · ${money(c.fields.amount)}` : ''}</option>)}</select></label>}
      {error && <div className="error" role="alert">{error}</div>}
      <div className="modal-actions"><button type="button" className="secondary" onClick={onClose}>Cancelar</button><button type="submit" className="primary" disabled={saving || !choice}>{saving ? 'Vinculando...' : 'Vincular'}</button></div>
    </form>
  </Modal>
}

function CaseStatus({ summary }) {
  return <span className={`badge badge-${summary.status.toLowerCase()}`}>{caseStatusLabels[summary.status] || summary.status}</span>
}

function Cases({ user, onExpired }) {
  const canEdit = user.role !== 'LEITOR'
  const [items, setItems] = useState(null)
  const [status, setStatus] = useState('ALL')
  const [creating, setCreating] = useState(false)
  const [error, setError] = useState('')
  const types = useCaseTypes(onExpired)
  async function load() {
    try { setError(''); setItems(await readJson(`/api/cases${status === 'ALL' ? '' : `?status=${status}`}`)) }
    catch (e) { e instanceof Unauthorized ? onExpired() : setError(e.message) }
  }
  useEffect(() => { load() }, [status])
  return <>
    <div className="page-heading"><div><div className="eyebrow">OPERAÇÃO</div><h1>Casos</h1><p>Pedidos de pagamento montados a partir das mensagens. Um caso só fica validado com a aprovação de quem decide e a revisão de quem confere a mesma versão.</p></div>
      {canEdit && <button className="primary" disabled={!types} onClick={() => setCreating(true)}><Icon name="plus" size={19}/> Novo caso</button>}</div>
    {error && <div className="error" role="alert">{error} <button onClick={load}>Tentar novamente</button></div>}
    <section className="panel requests">
      <div className="panel-head request-head"><div><h2>{items ? `${items.length} caso(s)` : 'Casos'}</h2><p>Mais recentes primeiro.</p></div>
        <div className="request-controls"><select value={status} onChange={e => setStatus(e.target.value)} aria-label="Filtrar por situação"><option value="ALL">Todas as situações</option>{Object.entries(caseStatusLabels).map(([key, label]) => <option key={key} value={key}>{label}</option>)}</select></div></div>
      {!items && !error && <p className="empty case-empty">Carregando...</p>}
      {items && <div className="table-wrap"><table><thead><tr><th>CASO</th><th>VALOR</th><th>FAVORECIDO</th><th>DESTINO</th><th>SITUAÇÃO</th><th>EVIDÊNCIAS</th><th>ATUALIZADO</th></tr></thead><tbody>
        {items.map(c => <tr key={c.id} className="case-row" onClick={() => { window.location.hash = `#casos/${c.id}` }}>
          <td><a className="item-title" href={`#casos/${c.id}`}>{c.code} · {c.fields.description || 'Sem descrição'}</a><span className="item-sub">Versão {c.version}{c.assignee ? ` · ${c.assignee}` : ''}</span></td>
          <td className="amount">{c.fields.amount ? money(c.fields.amount) : '—'}</td>
          <td>{c.fields.payee || '—'}</td>
          <td>{c.fields.destination || '—'}</td>
          <td><CaseStatus summary={c}/><span className="item-sub case-pending">{c.pending.map(p => p.detail).join(' · ')}</span></td>
          <td>{c.messageCount}</td>
          <td><span className="item-sub">{dateTime(c.updatedAt)}{c.updatedBy ? ` · ${c.updatedBy}` : ''}</span></td>
        </tr>)}
      </tbody></table>{items.length === 0 && <div className="empty-table">Nenhum caso{status === 'ALL' ? '' : ' nesta situação'}.</div>}</div>}
    </section>
    {creating && <CaseForm types={types} onClose={() => setCreating(false)} onSaved={detail => { window.location.hash = `#casos/${detail.summary.id}` }} onExpired={onExpired}/>}
  </>
}

function CaseDetail({ id, user, onExpired }) {
  const canEdit = user.role !== 'LEITOR'
  const [detail, setDetail] = useState(null)
  const [error, setError] = useState('')
  const [editing, setEditing] = useState(false)
  const [recording, setRecording] = useState(null)
  const [evidenceId, setEvidenceId] = useState(null)
  const types = useCaseTypes(onExpired)
  const fail = e => e instanceof Unauthorized ? onExpired() : setError(e.message)
  async function load() {
    try { setError(''); setDetail(await readJson(`/api/cases/${id}`)) }
    catch (e) { fail(e) }
  }
  useEffect(() => { load() }, [id])
  const { retry, busy } = useRetry(load, fail)
  async function reviewFlag(flag) {
    const note = window.prompt(flag.otherCaseId === Number(id)
      ? `O arquivo ${flag.fileName || ''} aparece em mais de uma mensagem deste caso. O que você conferiu? (ex.: reenvio do mesmo boleto)`
      : `O arquivo ${flag.fileName || ''} também está em ${flag.otherCode}. O que você conferiu? (ex.: despesas diferentes, parcelas)`)
    if (note === null) return
    try { setError(''); setDetail(await postJson(`/api/cases/${id}/flags/review`, { sha256: flag.sha256, otherCaseId: flag.otherCaseId, note })) }
    catch (e) { fail(e) }
  }
  async function voidExecution(event) {
    const reason = window.prompt(`Desfazer "${executionLabels[event.kind]}" de ${isoDate(event.occurredOn)}? O registro continua no histórico. Motivo:`)
    if (reason === null) return
    try { setError(''); setDetail(await postJson(`/api/cases/${id}/execution/${event.id}/void`, { reason })) }
    catch (e) { fail(e) }
  }
  async function unlink(message) {
    if (!window.confirm('Tirar esta mensagem da evidência do caso? Ela volta para a Entrada, e o vínculo removido fica registrado.')) return
    try { setError(''); setDetail(await readJson(`/api/cases/${id}/messages/${message.id}`, { method: 'DELETE' })) }
    catch (e) { fail(e) }
  }
  if (!detail) return error ? <div className="error" role="alert">{error} <button onClick={load}>Tentar novamente</button></div> : <p className="empty">Carregando...</p>
  const c = detail.summary
  const names = senderNames(detail.messages)
  const definition = types?.find(t => t.key === c.type)
  // One unlink button per message: on its first event (the original); edits and deletions go with it.
  const firstOfMessage = new Set()
  const seen = new Set()
  for (const m of detail.messages) { const key = `${m.chatId}|${m.externalId}`; if (!seen.has(key)) { seen.add(key); firstOfMessage.add(m.id) } }
  return <>
    <div className="page-heading"><div><div className="eyebrow">{definition ? definition.label.toUpperCase() : 'CASO'}</div><h1>{c.code} · {c.fields.description || 'Sem descrição'}</h1>
      <p>Versão {c.version} · criado por {c.createdBy} em {dateTime(c.createdAt)}{c.assignee ? ` · responsável ${c.assignee}` : ' · sem responsável'}</p></div>
      {canEdit && definition && <button className="primary" onClick={() => setEditing(true)}><Icon name="edit" size={17}/> Corrigir campos</button>}</div>
    {error && <div className="error" role="alert">{error} <button onClick={load}>Recarregar</button></div>}
    <section className="panel case-panel">
      <div className="panel-head"><div><h2>Situação</h2><p>{c.status === 'VALIDATED' ? 'Aprovado e revisado na versão atual.' : c.status === 'REFUSED' ? 'Recusa registrada. Uma correção de valor ou escopo pede nova decisão.' : 'O que falta para o caso seguir.'}</p></div><CaseStatus summary={c}/></div>
      {c.pending.length > 0 && <ul className="case-pending-list">{c.pending.map(p => <li key={p.code} className={`pending-${p.code.toLowerCase()}`}>{p.detail}</li>)}</ul>}
      {c.flags.length > 0 && <FlagList summary={c} canEdit={canEdit} onReview={reviewFlag}/>}
    </section>
    <DecisionPanel detail={detail} canEdit={canEdit} onDecide={messageId => { setEvidenceId(messageId || null); setRecording('decision') }}
      onReview={() => setRecording('review')} onAsk={() => setRecording('ask')}/>
    {c.type === 'PAYMENT' && <ExecutionPanel detail={detail} canEdit={canEdit} onRecord={() => setRecording('execution')} onVoid={voidExecution}/>}
    <section className="panel case-panel">
      <div className="panel-head"><div><h2>Campos da versão {c.version}</h2><p>Valores atuais. As versões anteriores estão no histórico abaixo.</p></div></div>
      <dl className="case-fields">{definition?.fields.map(f => <div key={f.name} className={!c.fields[f.name] && f.required ? 'field-missing' : ''}>
        <dt>{f.label}</dt><dd>{c.fields[f.name] ? fieldText(f, c.fields[f.name]) : f.required ? 'Falta informar' : '—'}</dd></div>)}</dl>
    </section>
    <section className="panel message-list">
      <div className="panel-head"><div><h2>Evidências</h2><p>{detail.messages.length ? 'Mensagens vinculadas, em ordem de envio, com edições e exclusões.' : 'Nenhuma mensagem vinculada.'}{canEdit ? ' Para juntar mensagens, use a Entrada.' : ''}</p></div>
        {canEdit && <a className="secondary" href="#entrada">Abrir Entrada</a>}</div>
      {detail.messages.map(m => <MessageCard key={m.id} message={m} names={names} caseId={c.id} canOpen={canEdit} onRetry={canEdit ? retry : null} busy={busy}
        actions={canEdit && firstOfMessage.has(m.id) ? <button type="button" className="link-button message-action" onClick={() => unlink(m)}>Desvincular</button> : null}/>)}
    </section>
    <section className="panel case-panel">
      <div className="panel-head"><div><h2>Histórico de versões</h2><p>Cada correção cria uma versão; nenhuma é apagada.</p></div></div>
      <ol className="versions">{detail.versions.map((v, i) => {
        const previous = detail.versions[i + 1]
        const changes = previous && definition ? definition.fields.filter(f => (v.fields[f.name] ?? '') !== (previous.fields[f.name] ?? '')) : []
        return <li key={v.version}>
          <div className="version-head"><strong>Versão {v.version}</strong><span>{dateTime(v.createdAt)} · {v.createdBy}</span></div>
          <p>{v.reason}</p>
          {changes.length > 0 && <ul className="version-changes">{changes.map(f => <li key={f.name}><span>{f.label}:</span> {fieldText(f, previous.fields[f.name])} → <strong>{fieldText(f, v.fields[f.name])}</strong></li>)}</ul>}
        </li>
      })}</ol>
    </section>
    {recording === 'execution' && <ExecutionForm detail={detail} onClose={() => setRecording(null)} onSaved={updated => { setDetail(updated); setRecording(null) }} onExpired={onExpired}/>}
    {recording === 'ask' && <AskForm detail={detail} onClose={() => setRecording(null)} onSaved={updated => { setDetail(updated); setRecording(null) }} onExpired={onExpired}/>}
    {recording === 'decision' && <DecisionForm detail={detail} initialMessageId={evidenceId} onClose={() => setRecording(null)} onSaved={updated => { setDetail(updated); setRecording(null) }} onExpired={onExpired}/>}
    {recording === 'review' && <ReviewForm detail={detail} onClose={() => setRecording(null)} onSaved={updated => { setDetail(updated); setRecording(null) }} onExpired={onExpired}/>}
    {editing && types && <CaseForm types={types} detail={detail} onClose={() => setEditing(false)} onSaved={updated => { setDetail(updated); setEditing(false) }} onExpired={onExpired}/>}
  </>
}

const resultLabels = { APPROVED: 'Aprovado', REFUSED: 'Recusado', CANCELLED: 'Cancelada' }
const resultBadges = { APPROVED: 'badge-validated', REFUSED: 'badge-refused', CANCELLED: 'badge-inactive' }
const reasonLabels = { MISSING_DATA: 'Falta dado', AWAITING_DECISION: 'Falta decisão', AWAITING_REVIEW: 'Aguardando revisão', MEDIA_FAILED: 'Anexo com falha', MEDIA_PENDING: 'Anexo aguardando download', DECISION_WARNING: 'Aviso de alçada', ANSWER_RECEIVED: 'Resposta recebida', DUPLICATE_FILE: 'Possível duplicidade', EXECUTION_WARNING: 'Execução sem validação' }
const openStatuses = ['AWAITING_DATA', 'AWAITING_DECISION', 'AWAITING_REVIEW']
const describeRule = a => `${a.scope || 'qualquer destino'}, ${a.maxAmount ? `até ${money(a.maxAmount)}` : 'sem limite'}`
const snippet = (text, size = 70) => !text ? '' : text.length > size ? `${text.slice(0, size)}…` : text

function DecisionPanel({ detail, canEdit, onDecide, onReview, onAsk }) {
  const c = detail.summary
  const byId = Object.fromEntries(detail.messages.map(m => [m.id, m]))
  const names = senderNames(detail.messages)
  const evidence = d => d.evidenceMessageId && byId[d.evidenceMessageId]
  return <section className="panel case-panel">
    <div className="panel-head"><div><h2>Decisão e revisão</h2><p>Decisão: quem autorizou, com a mensagem que prova. Revisão: quem conferiu campos e evidências desta versão.</p></div>
      {canEdit && <div className="heading-actions">
        {c.type === 'PAYMENT' && <button type="button" className="secondary" onClick={onAsk} disabled={c.status === 'AWAITING_DATA'} title={c.status === 'AWAITING_DATA' ? 'Complete os dados antes' : undefined}>Perguntar no WhatsApp</button>}
        <button type="button" className="secondary" onClick={onReview} disabled={!!c.review || c.status === 'AWAITING_DATA'} title={c.review ? 'Versão já revisada' : c.status === 'AWAITING_DATA' ? 'Complete os dados antes' : undefined}>Registrar revisão</button>
        <button type="button" className="primary" onClick={() => onDecide()}>Registrar decisão</button>
      </div>}</div>
    <div className="decision-grid">
      <div>
        <dt>Decisão vigente</dt>
        {c.decision ? <dd><span className={`badge ${resultBadges[c.decision.result]}`}>{resultLabels[c.decision.result]}</span> por <strong>{c.decision.authorName}</strong> em {dateTime(c.decision.decidedAt)}
          <small className={c.decision.competence === 'MATCH' ? 'competence-ok' : 'competence-warning'}>{c.decision.competenceNote}</small></dd>
          : <dd className="muted">Nenhuma para a versão {c.version}.</dd>}
      </div>
      <div>
        <dt>Revisão da versão {c.version}</dt>
        {c.review ? <dd>Conferida por <strong>{c.review.reviewedBy}</strong> em {dateTime(c.review.reviewedAt)}{c.review.note && <small>{c.review.note}</small>}</dd>
          : <dd className="muted">Não revisada.</dd>}
      </div>
    </div>
    {detail.questions.length > 0 && <div className="questions">
      <h3>Perguntas no WhatsApp</h3>
      <ol>{detail.questions.map(q => <li key={q.id}>
        <div className="version-head"><strong>{q.chatName || q.chatId}</strong><span>versão {q.version} · enviada em {dateTime(q.sentAt)} por {q.sentBy}</span></div>
        {q.answers.length === 0 ? <p className="muted">Sem resposta citando a pergunta. Silêncio não é aprovação.</p>
          : <ul className="answers">{q.answers.map(a => <li key={a.messageId} className={a.open ? 'answer-open' : ''}>
              <span><strong>{person(a.senderName, a.sender)}</strong> · {dateTime(a.messageAt)}: “{snippet(a.text, 140)}”</span>
              {a.open && canEdit ? <button type="button" className="link-button" onClick={() => onDecide(a.messageId)}>Registrar decisão com esta resposta</button>
                : !a.open && <small className="muted">já considerada</small>}
            </li>)}</ul>}
      </li>)}</ol>
    </div>}
    {(detail.decisions.length > 0 || detail.reviews.length > 0) && <ol className="versions decision-history">
      {[...detail.decisions.map(d => ({ kind: 'decision', at: d.recordedAt, d })), ...detail.reviews.map(r => ({ kind: 'review', at: r.reviewedAt, r }))]
        .sort((a, b) => b.at.localeCompare(a.at)).map(item => item.kind === 'decision'
          ? <li key={`d${item.d.id}`}>
              <div className="version-head"><span className={`badge ${resultBadges[item.d.result]}`}>{resultLabels[item.d.result]}</span><strong>{item.d.authorName}</strong><span>versão {item.d.version} · decidido em {dateTime(item.d.decidedAt)} · registrado por {item.d.recordedBy}</span></div>
              <p className={item.d.competence === 'MATCH' ? '' : 'competence-warning'}>{item.d.competenceNote}</p>
              {evidence(item.d) && <p className="decision-evidence">Mensagem de {person(evidence(item.d).senderName || names[evidence(item.d).sender], evidence(item.d).sender)}: “{snippet(evidence(item.d).text, 140)}”</p>}
              {item.d.note && <p>{item.d.note}</p>}
            </li>
          : <li key={`r${item.r.id}`}>
              <div className="version-head"><span className="badge">Revisão</span><strong>{item.r.reviewedBy}</strong><span>versão {item.r.version} · {dateTime(item.r.reviewedAt)}</span></div>
              {item.r.note && <p>{item.r.note}</p>}
            </li>)}
    </ol>}
  </section>
}

function DecisionForm({ detail, initialMessageId, onClose, onSaved, onExpired }) {
  const c = detail.summary
  const [rules, setRules] = useState([])
  const [result, setResult] = useState('APPROVED')
  const [messageId, setMessageId] = useState(initialMessageId ? String(initialMessageId) : '')
  const [approverId, setApproverId] = useState('')
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState('')
  useEffect(() => {
    readJson('/api/approvers').then(list => setRules(list.filter(a => a.active && a.caseType === c.type)))
      .catch(e => e instanceof Unauthorized ? onExpired() : setRules([]))
  }, [])
  const names = senderNames(detail.messages)
  // Only the original text of each message is offered; our own messages (the account) are never a decision.
  const candidates = detail.messages.filter(m => m.eventType !== 'DELETE' && m.text && m.sender !== m.account)
  async function submit(event) {
    event.preventDefault()
    const form = new FormData(event.currentTarget)
    setSaving(true); setError('')
    try {
      onSaved(await postJson(`/api/cases/${c.id}/decisions`, {
        version: c.version, result,
        evidenceMessageId: messageId ? Number(messageId) : null,
        approverId: approverId ? Number(approverId) : null,
        authorName: form.get('authorName') || null,
        note: form.get('note') || null,
      }))
    } catch (e) { e instanceof Unauthorized ? onExpired() : setError(e.message) }
    finally { setSaving(false) }
  }
  return <Modal onClose={onClose} eyebrow={`${c.code} · VERSÃO ${c.version}`} title="Registrar decisão"
    intro="Registre a decisão de quem tem competência, como foi dada (de preferência a mensagem no grupo). Silêncio ou resumo sem confirmação não é aprovação.">
    <form onSubmit={submit}>
      <fieldset className="choice"><legend>Resultado</legend>
        {['APPROVED', 'REFUSED', ...(c.decision ? ['CANCELLED'] : [])].map(r => <label key={r}><input type="radio" name="result" checked={result === r} onChange={() => setResult(r)}/> {r === 'CANCELLED' ? 'Cancelar a decisão vigente' : resultLabels[r]}</label>)}
      </fieldset>
      <label>Mensagem com a decisão<select value={messageId} onChange={e => setMessageId(e.target.value)}>
        <option value="">Sem mensagem (decisão por outro meio)</option>
        {candidates.map(m => <option key={m.id} value={m.id}>{person(m.senderName || names[m.sender], m.sender)} · {dateTime(m.messageAt)} · {snippet(m.text, 50)}</option>)}
      </select><small className="field-help">Só aparecem mensagens vinculadas ao caso. A data da decisão é a da mensagem.</small></label>
      <label>Quem decidiu<select value={approverId} onChange={e => setApproverId(e.target.value)}>
        <option value="">{messageId ? 'Quem enviou a mensagem' : 'Informar o nome abaixo'}</option>
        {rules.map(a => <option key={a.id} value={a.id}>{a.name} · {describeRule(a)}</option>)}
      </select><small className="field-help">A matriz de alçadas ainda não foi validada pela equipe: fora dela, a decisão é registrada com aviso.</small></label>
      {!approverId && !messageId && <label>Nome de quem decidiu<input name="authorName" maxLength="100" required placeholder="Ex.: Seu Augusto, por telefone"/></label>}
      <label>Observação (opcional)<input name="note" maxLength="500"/></label>
      {error && <div className="error" role="alert">{error}</div>}
      <div className="modal-actions"><button type="button" className="secondary" onClick={onClose}>Cancelar</button><button type="submit" className="primary" disabled={saving}>{saving ? 'Registrando...' : 'Registrar decisão'}</button></div>
    </form>
  </Modal>
}

function FlagList({ summary: c, canEdit, onReview }) {
  return <div className="flags">
    <h3>Sinais de duplicidade</h3>
    <p className="muted">Arquivo igual não prova despesa repetida. Nada é juntado nem apagado: confira e registre o que encontrou.</p>
    <ul>{c.flags.map(f => <li key={`${f.sha256}-${f.otherCaseId}`} className={f.reviewedAt ? 'flag-reviewed' : 'flag-open'}>
      <span>{f.fileName || 'Arquivo'} · {f.otherCaseId === c.id ? 'enviado mais de uma vez neste caso' : <>também em <a href={`#casos/${f.otherCaseId}`}>{f.otherCode}</a></>}</span>
      {f.reviewedAt ? <small>Conferido por {f.reviewedBy} em {dateTime(f.reviewedAt)}: {f.note}</small>
        : canEdit && <button type="button" className="link-button" onClick={() => onReview(f)}>Marcar como conferido</button>}
    </li>)}</ul>
  </div>
}

const executionLabels = { LAUNCHED: 'Lançado', PAID: 'Pago', WRITTEN_OFF: 'Baixado', RECONCILED: 'Conciliado' }
const executionHelp = { LAUNCHED: 'Lançamento no Realtec', PAID: 'Pagamento feito', WRITTEN_OFF: 'Baixa do título', RECONCILED: 'Conciliação do mês' }

function ExecutionPanel({ detail, canEdit, onRecord, onVoid }) {
  const c = detail.summary
  const byId = Object.fromEntries(detail.messages.map(m => [m.id, m]))
  return <section className="panel case-panel">
    <div className="panel-head"><div><h2>Execução financeira</h2><p>O que o escritório e quem paga confirmaram, com evidência. Não há ordem obrigatória: pagamento direto pode vir antes do lançamento.</p></div>
      {canEdit && <button type="button" className="secondary" onClick={onRecord}>Registrar execução</button>}</div>
    <dl className="execution-grid">{Object.keys(executionLabels).map(kind => {
      const e = c.execution[kind]
      return <div key={kind} className={e ? 'execution-done' : ''}><dt>{executionLabels[kind]}</dt>
        {e ? <dd><strong>{isoDate(e.occurredOn)}</strong> · {e.responsible}</dd> : <dd className="muted">Não informado</dd>}</div>
    })}</dl>
    {detail.executions.length > 0 && <ol className="versions decision-history">{detail.executions.map(e => <li key={e.id} className={e.voidedAt ? 'execution-voided' : ''}>
      <div className="version-head"><span className="badge">{executionLabels[e.kind]}</span><strong>{e.responsible}</strong>
        <span>em {isoDate(e.occurredOn)} · versão {e.version} · registrado por {e.recordedBy} em {dateTime(e.recordedAt)}</span>
        {canEdit && !e.voidedAt && <button type="button" className="link-button message-action" onClick={() => onVoid(e)}>Desfazer</button>}</div>
      {e.reference && <p>Referência: {e.reference}</p>}
      {e.evidenceMessageId && byId[e.evidenceMessageId] && <p className="decision-evidence">Mensagem: “{snippet(byId[e.evidenceMessageId].text || (byId[e.evidenceMessageId].attachments[0] || {}).fileName, 120)}”</p>}
      {e.note && <p>{e.note}</p>}
      {e.voidedAt && <p className="competence-warning">Desfeito por {e.voidedBy} em {dateTime(e.voidedAt)}: {e.voidReason}</p>}
    </li>)}</ol>}
  </section>
}

function ExecutionForm({ detail, onClose, onSaved, onExpired }) {
  const c = detail.summary
  const [kind, setKind] = useState(c.execution.LAUNCHED ? (c.execution.PAID ? 'WRITTEN_OFF' : 'PAID') : 'LAUNCHED')
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState('')
  const names = senderNames(detail.messages)
  const candidates = detail.messages.filter(m => m.eventType !== 'DELETE' && (m.text || m.attachments.length))
  const validated = c.status === 'VALIDATED'
  async function submit(event) {
    event.preventDefault()
    const form = new FormData(event.currentTarget)
    setSaving(true); setError('')
    try {
      onSaved(await postJson(`/api/cases/${c.id}/execution`, {
        version: c.version, kind, occurredOn: form.get('occurredOn'), responsible: form.get('responsible'),
        reference: form.get('reference') || null, evidenceMessageId: form.get('evidence') ? Number(form.get('evidence')) : null,
        note: form.get('note') || null,
      }))
    } catch (e) { e instanceof Unauthorized ? onExpired() : setError(e.message) }
    finally { setSaving(false) }
  }
  return <Modal onClose={onClose} eyebrow={`${c.code} · VERSÃO ${c.version}`} title="Registrar execução"
    intro="Registre só o que já aconteceu e foi confirmado. O app não lança nem paga nada.">
    <form onSubmit={submit}>
      <fieldset className="choice"><legend>Etapa</legend>
        {Object.keys(executionLabels).map(k => <label key={k} title={executionHelp[k]}><input type="radio" name="kind" checked={kind === k} onChange={() => setKind(k)}/> {executionLabels[k]}</label>)}
      </fieldset>
      <div className="form-grid">
        <label>Data<input name="occurredOn" type="date" required max={today()} defaultValue={today()}/></label>
        <label>Quem fez<input name="responsible" required maxLength="100" placeholder="Ex.: Heloísa"/></label>
      </div>
      <label>Mensagem com a evidência<select name="evidence" defaultValue="">
        <option value="">Nenhuma (informar a referência)</option>
        {candidates.map(m => <option key={m.id} value={m.id}>{m.sender === m.account ? 'Esta conta' : person(m.senderName || names[m.sender], m.sender)} · {dateTime(m.messageAt)} · {snippet(m.text || m.attachments.map(a => a.fileName || kindLabels[a.kind]).join(', '), 50)}</option>)}
      </select></label>
      <label>Referência<input name="reference" maxLength="200" placeholder="Nº do lançamento, do comprovante ou do extrato"/><small className="field-help">Mensagem ou referência: ao menos uma das duas.</small></label>
      <label>Observação{validated ? ' (opcional)' : ''}<input name="note" maxLength="500" required={!validated} placeholder={validated ? '' : 'Caso ainda não validado: explique (ex.: pagamento direto)'}/></label>
      {error && <div className="error" role="alert">{error}</div>}
      <div className="modal-actions"><button type="button" className="secondary" onClick={onClose}>Cancelar</button><button type="submit" className="primary" disabled={saving}>{saving ? 'Registrando...' : 'Registrar'}</button></div>
    </form>
  </Modal>
}

function AskForm({ detail, onClose, onSaved, onExpired }) {
  const c = detail.summary
  const [preview, setPreview] = useState(null)
  const [chatId, setChatId] = useState('')
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState('')
  const fail = e => e instanceof Unauthorized ? onExpired() : setError(e.message)
  useEffect(() => {
    readJson(`/api/cases/${c.id}/ask`).then(p => { setPreview(p); setChatId(p.chatId || '') }).catch(fail)
  }, [])
  async function submit(event) {
    event.preventDefault()
    setSaving(true); setError('')
    try { onSaved(await postJson(`/api/cases/${c.id}/ask`, { version: c.version, chatId })) }
    catch (e) { fail(e) }
    finally { setSaving(false) }
  }
  return <Modal onClose={onClose} eyebrow={`${c.code} · VERSÃO ${c.version}`} title="Perguntar no WhatsApp"
    intro="A mensagem vai para a conversa escolhida. A resposta que citar a pergunta entra no caso; a decisão só vale depois que alguém a registrar aqui.">
    {!preview ? (error ? <div className="error" role="alert">{error}</div> : <p className="empty">Carregando...</p>)
      : <form onSubmit={submit}>
        <label>Conversa<select value={chatId} onChange={e => setChatId(e.target.value)} required>
          <option value="">Escolha a conversa</option>
          {preview.chats.map(ch => <option key={ch.chatId} value={ch.chatId}>{ch.name}</option>)}
        </select><small className="field-help">Só conversas com captura autorizada: é por elas que a resposta volta ao app.</small></label>
        <div><span className="field-label">Mensagem</span><pre className="question-preview">{preview.text}</pre></div>
        {error && <div className="error" role="alert">{error}</div>}
        <div className="modal-actions"><button type="button" className="secondary" onClick={onClose}>Cancelar</button><button type="submit" className="primary" disabled={saving || !chatId}>{saving ? 'Enviando...' : 'Enviar pergunta'}</button></div>
      </form>}
  </Modal>
}

function ReviewForm({ detail, onClose, onSaved, onExpired }) {
  const c = detail.summary
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState('')
  async function submit(event) {
    event.preventDefault()
    setSaving(true); setError('')
    try { onSaved(await postJson(`/api/cases/${c.id}/reviews`, { version: c.version, note: new FormData(event.currentTarget).get('note') || null })) }
    catch (e) { e instanceof Unauthorized ? onExpired() : setError(e.message) }
    finally { setSaving(false) }
  }
  return <Modal onClose={onClose} eyebrow={`${c.code} · VERSÃO ${c.version}`} title="Registrar revisão"
    intro="A revisão confirma que os campos desta versão correspondem às evidências e que as mensagens certas estão vinculadas. Ela não substitui a decisão de quem autoriza.">
    <form onSubmit={submit}>
      <label className="confirm"><input type="checkbox" required/> Conferi valor, favorecido, destino e descrição com as mensagens e anexos do caso.</label>
      <label>Observação (opcional)<input name="note" maxLength="500" placeholder="Ex.: valor confere com o boleto"/></label>
      {error && <div className="error" role="alert">{error}</div>}
      <div className="modal-actions"><button type="button" className="secondary" onClick={onClose}>Cancelar</button><button type="submit" className="primary" disabled={saving}>{saving ? 'Registrando...' : 'Registrar revisão'}</button></div>
    </form>
  </Modal>
}

function Pendencies({ onExpired }) {
  const [items, setItems] = useState(null)
  const [reason, setReason] = useState('ALL')
  const [error, setError] = useState('')
  async function load() {
    try { setError(''); setItems(await readJson('/api/cases')) }
    catch (e) { e instanceof Unauthorized ? onExpired() : setError(e.message) }
  }
  useEffect(() => { load() }, [])
  // Open cases, plus closed ones with an active signal (warning or failed attachment).
  const open = (items || []).filter(c => openStatuses.includes(c.status) || c.pending.some(p => ['DECISION_WARNING', 'MEDIA_FAILED', 'ANSWER_RECEIVED', 'DUPLICATE_FILE', 'EXECUTION_WARNING'].includes(p.code)))
  const counts = {}
  for (const c of open) for (const p of c.pending) counts[p.code] = (counts[p.code] || 0) + 1
  const visible = reason === 'ALL' ? open : open.filter(c => c.pending.some(p => p.code === reason))
  return <>
    <div className="page-heading"><div><div className="eyebrow">OPERAÇÃO</div><h1>Pendências</h1><p>Casos que ainda precisam de alguém, com o motivo. Silêncio não aprova nem recusa: o caso fica aqui até haver decisão.</p></div>
      <button className="refresh" onClick={load} title="Atualizar" aria-label="Atualizar"><Icon name="refresh" size={17}/></button></div>
    {error && <div className="error" role="alert">{error} <button onClick={load}>Tentar novamente</button></div>}
    <div className="reason-filters" role="group" aria-label="Filtrar por motivo">
      <button type="button" className={reason === 'ALL' ? 'chip chip-active' : 'chip'} onClick={() => setReason('ALL')}>Todas <strong>{open.length}</strong></button>
      {Object.keys(reasonLabels).filter(code => counts[code]).map(code => <button type="button" key={code} className={reason === code ? 'chip chip-active' : 'chip'} onClick={() => setReason(code)}>{reasonLabels[code]} <strong>{counts[code]}</strong></button>)}
    </div>
    <section className="panel requests">
      {!items && !error && <p className="empty case-empty">Carregando...</p>}
      {items && <div className="table-wrap"><table><thead><tr><th>CASO</th><th>VALOR</th><th>SITUAÇÃO</th><th>MOTIVO</th><th>RESPONSÁVEL</th><th>ATUALIZADO</th></tr></thead><tbody>
        {visible.map(c => <tr key={c.id} className="case-row" onClick={() => { window.location.hash = `#casos/${c.id}` }}>
          <td><a className="item-title" href={`#casos/${c.id}`}>{c.code} · {c.fields.description || 'Sem descrição'}</a><span className="item-sub">{c.fields.payee || 'Favorecido não informado'} · {c.fields.destination || 'destino não informado'}</span></td>
          <td className="amount">{c.fields.amount ? money(c.fields.amount) : '—'}</td>
          <td><CaseStatus summary={c}/></td>
          <td className="reason-cell">{c.pending.map(p => <span key={p.code} className={`reason reason-${p.code.toLowerCase()}`}>{p.detail}</span>)}</td>
          <td>{c.assignee || '—'}</td>
          <td><span className="item-sub">{dateTime(c.updatedAt)}</span></td>
        </tr>)}
      </tbody></table>{visible.length === 0 && <div className="empty-table">Nada pendente{reason === 'ALL' ? '' : ' por este motivo'}.</div>}</div>}
    </section>
  </>
}

function Approvers({ user, onExpired }) {
  const isAdmin = user.role === 'ADMIN'
  const [items, setItems] = useState(null)
  const [editing, setEditing] = useState(null)
  const [error, setError] = useState('')
  const types = useCaseTypes(onExpired)
  async function load() {
    try { setError(''); setItems(await readJson('/api/approvers')) }
    catch (e) { e instanceof Unauthorized ? onExpired() : setError(e.message) }
  }
  useEffect(() => { load() }, [])
  const typeLabel = key => types?.find(t => t.key === key)?.label || key
  return <>
    <div className="page-heading"><div><div className="eyebrow">OPERAÇÃO</div><h1>Alçadas</h1><p>Quem pode decidir o quê. A decisão é reconhecida pelo telefone de quem respondeu no grupo. Enquanto a equipe não validar esta matriz, ela só gera aviso e não impede a validação.</p></div>
      {isAdmin && <button className="primary" onClick={() => setEditing({})}><Icon name="plus" size={19}/> Nova regra</button>}</div>
    {error && <div className="error" role="alert">{error} <button onClick={load}>Tentar novamente</button></div>}
    <section className="panel requests">
      {!items && !error && <p className="empty case-empty">Carregando...</p>}
      {items && <div className="table-wrap"><table><thead><tr><th>PESSOA</th><th>TIPO DE CASO</th><th>ESCOPO</th><th>LIMITE</th><th>SITUAÇÃO</th>{isAdmin && <th/>}</tr></thead><tbody>
        {items.map(a => <tr key={a.id} className={a.active ? '' : 'user-inactive'}>
          <td><span className="item-title">{a.name}</span><span className="item-sub">{[a.phone, a.email].filter(Boolean).join(' · ')}</span></td>
          <td>{typeLabel(a.caseType)}</td>
          <td>{a.scope || 'Qualquer destino'}</td>
          <td className="amount">{a.maxAmount ? money(a.maxAmount) : 'Sem limite'}</td>
          <td><span className={`badge ${a.active ? 'badge-paid' : 'badge-inactive'}`}>{a.active ? 'Ativa' : 'Inativa'}</span></td>
          {isAdmin && <td><button type="button" className="icon-button" onClick={() => setEditing(a)} aria-label={`Editar regra de ${a.name}`}><Icon name="edit" size={15}/></button></td>}
        </tr>)}
      </tbody></table>{items.length === 0 && <div className="empty-table">Nenhuma regra cadastrada. As decisões são registradas com o aviso “matriz sem regras”.</div>}</div>}
    </section>
    {editing && types && <ApproverForm rule={editing.id ? editing : null} types={types.filter(t => t.available)} onClose={() => setEditing(null)} onSaved={() => { setEditing(null); load() }} onExpired={onExpired}/>}
  </>
}

function ApproverForm({ rule, types, onClose, onSaved, onExpired }) {
  const { saving, error, save } = useSave(onSaved, onExpired)
  function submit(event) {
    event.preventDefault()
    const fields = Object.fromEntries(new FormData(event.currentTarget))
    fields.active = fields.active === 'on'
    save(() => rule ? putJson(`/api/approvers/${rule.id}`, fields) : postJson('/api/approvers', fields))
  }
  return <Modal onClose={onClose} eyebrow="MATRIZ DE ALÇADAS" title={rule ? `Editar regra de ${rule.name}` : 'Nova regra'}
    intro="Uma regra por combinação de pessoa, escopo e limite. Regras não são apagadas: desative a que deixou de valer.">
    <form onSubmit={submit}>
      <label>Nome<input name="name" required maxLength="100" autoFocus defaultValue={rule?.name} placeholder="Ex.: Heloísa"/></label>
      <div className="form-grid">
        <label>WhatsApp<input name="phone" inputMode="numeric" defaultValue={rule?.phone ?? ''} placeholder="5591999990000"/></label>
        <label>E-mail (opcional)<input name="email" type="email" maxLength="254" defaultValue={rule?.email ?? ''}/></label>
      </div>
      <label>Tipo de caso<select name="caseType" defaultValue={rule?.caseType ?? types[0]?.key}>{types.map(t => <option key={t.key} value={t.key}>{t.label}</option>)}</select></label>
      <div className="form-grid">
        <label>Escopo (opcional)<input name="scope" maxLength="200" defaultValue={rule?.scope ?? ''} placeholder="Ex.: obra"/>
          <small className="field-help">Parte do destino do caso. Vazio: qualquer destino.</small></label>
        <label>Limite (R$, opcional)<input name="maxAmount" inputMode="decimal" defaultValue={rule?.maxAmount?.replace('.', ',') ?? ''} placeholder="Ex.: 5.000,00"/>
          <small className="field-help">Vazio: sem limite.</small></label>
      </div>
      <label className="confirm"><input type="checkbox" name="active" defaultChecked={rule ? rule.active : true}/> Regra ativa</label>
      {error && <div className="error" role="alert">{error}</div>}
      <div className="modal-actions"><button type="button" className="secondary" onClick={onClose}>Cancelar</button><button type="submit" className="primary" disabled={saving}>{saving ? 'Salvando...' : rule ? 'Salvar regra' : 'Cadastrar regra'}</button></div>
    </form>
  </Modal>
}

const sourceLabels = { tela: 'Salvo na tela', '.env': 'Do .env', 'padrão': 'Padrão' }
const connectionLabels = { open: 'Conectado', connecting: 'Aguardando pareamento', close: 'Desconectado', not_created: 'Instância não criada', unknown: 'Estado desconhecido' }

function Integrations({ onExpired }) {
  const [items, setItems] = useState(null)
  const [error, setError] = useState('')
  async function load() {
    try { setError(''); setItems(await readJson('/api/integrations')) }
    catch (e) { e instanceof Unauthorized ? onExpired() : setError(e.message) }
  }
  useEffect(() => { load() }, [])
  return <>
    <div className="page-heading"><div><div className="eyebrow">CONFIGURAÇÃO</div><h1>Integrações</h1><p>Dados dos serviços externos. O valor salvo aqui tem prioridade sobre o <code>.env</code>; deixe um campo vazio para voltar ao valor do <code>.env</code>. Chaves e senhas ficam só no <code>.env</code>.</p></div></div>
    {error && <div className="error" role="alert">{error} <button onClick={load}>Tentar novamente</button></div>}
    {!items && !error && <p className="empty">Carregando...</p>}
    {items?.map(item => <IntegrationCard key={item.key} integration={item} onSaved={updated => setItems(list => list.map(i => i.key === updated.key ? updated : i))} onExpired={onExpired}/>)}
    {items && <ChatExportImport onExpired={onExpired}/>}
  </>
}

const exportZones = [['America/Sao_Paulo', 'Brasília'], ['America/Cuiaba', 'Cuiabá (MT)'], ['America/Campo_Grande', 'Campo Grande (MS)'], ['America/Porto_Velho', 'Porto Velho (RO)'], ['America/Manaus', 'Manaus (AM)'], ['America/Rio_Branco', 'Rio Branco (AC)']]
const dateOrderLabels = { AUTO: 'Descobrir pelo arquivo', DMY: 'Dia/mês (31/12)', MDY: 'Mês/dia (12/31)' }
// "Conversa do WhatsApp com Pagamentos (2).zip" -> "Pagamentos"
const chatNameFrom = fileName => fileName.replace(/\.(zip|txt)$/i, '').replace(/\s*\(\d+\)$/, '').replace(/^(conversa do whatsapp com|whatsapp chat with|whatsapp chat -|chat de whatsapp con)\s*/i, '').trim().slice(0, 120)

function ChatExportImport({ onExpired }) {
  const [file, setFile] = useState(null)
  const [form, setForm] = useState({ chatName: '', dateOrder: 'AUTO', zone: 'America/Sao_Paulo' })
  const [preview, setPreview] = useState(null)
  const [result, setResult] = useState(null)
  const [busy, setBusy] = useState('')
  const [error, setError] = useState('')
  const reset = () => { setPreview(null); setResult(null); setError('') }
  const set = (name, value) => { setForm(f => ({ ...f, [name]: value })); reset() }
  function choose(event) {
    const chosen = event.target.files[0] || null
    setFile(chosen); reset()
    if (chosen) setForm(f => ({ ...f, chatName: chatNameFrom(chosen.name) }))
  }
  async function send(dryRun) {
    const body = new FormData()
    body.append('file', file)
    Object.entries(form).forEach(([key, value]) => body.append(key, value))
    body.append('dryRun', String(dryRun))
    setBusy(dryRun ? 'preview' : 'import'); setError('')
    try {
      const summary = await readJson('/api/integrations/whatsapp-export', { method: 'POST', body })
      if (dryRun) setPreview(summary)
      else setResult(summary)
    } catch (e) { e instanceof Unauthorized ? onExpired() : setError(e.message) }
    finally { setBusy('') }
  }
  const shown = result || preview
  return <section className="panel integration">
    <div className="panel-head"><div><h2>Importar conversa exportada do WhatsApp</h2><p>Para testar com o histórico de um grupo antes da captura contínua. No celular: abra o grupo → Mais → Exportar conversa → <strong>Anexar mídia</strong>, e envie aqui o .zip (ou só o .txt). As mensagens entram na Entrada como as recebidas pelo conector. Importar o mesmo arquivo de novo não duplica nada; uma exportação mais nova acrescenta só o que faltava.</p></div></div>
    <form className="integration-form" onSubmit={e => { e.preventDefault(); send(true) }}>
      <div className="integration-field"><div className="integration-label"><span>Arquivo exportado</span></div>
        <input type="file" accept=".zip,.txt,application/zip,text/plain" onChange={choose}/>
        <small>Até 100 MB. Cada anexo segue o limite de MEDIA_MAX_BYTES.</small></div>
      <div className="export-options">
        <div className="integration-field"><div className="integration-label"><span>Nome da conversa no app</span></div>
          <input value={form.chatName} maxLength={120} onChange={e => set('chatName', e.target.value)} placeholder="Pagamentos Fazenda"/>
          <small>Use sempre o mesmo nome para o mesmo grupo.</small></div>
        <div className="integration-field"><div className="integration-label"><span>Fuso do celular que exportou</span></div>
          <select value={form.zone} onChange={e => set('zone', e.target.value)}>{exportZones.map(([id, label]) => <option key={id} value={id}>{label}</option>)}</select>
          <small>O arquivo traz a hora local, sem fuso.</small></div>
        <div className="integration-field"><div className="integration-label"><span>Ordem da data</span></div>
          <select value={form.dateOrder} onChange={e => set('dateOrder', e.target.value)}>{Object.entries(dateOrderLabels).map(([id, label]) => <option key={id} value={id}>{label}</option>)}</select>
          <small>Só mude se a conferência mostrar datas trocadas.</small></div>
      </div>
      {error && <div className="error" role="alert">{error}</div>}
      {shown && <ExportSummary summary={shown}/>}
      <div className="integration-actions">
        {result && <><span className="saved">Importação concluída.</span><a className="secondary" href="#entrada">Abrir Entrada</a></>}
        <button type="submit" className="secondary" disabled={!file || !form.chatName.trim() || !!busy}>{busy === 'preview' ? 'Conferindo...' : 'Conferir arquivo'}</button>
        <button type="button" className="primary" disabled={!preview || !!result || !!busy} onClick={() => send(false)} title={preview ? '' : 'Confira o arquivo antes de importar'}>{busy === 'import' ? 'Importando...' : `Importar ${preview ? preview.messages : ''} mensagem(ns)`}</button>
      </div>
    </form>
  </section>
}

function ExportSummary({ summary: s }) {
  const rows = [
    ['Arquivo da conversa', s.textFile],
    ['Mensagens', `${integer(s.messages)} de ${integer(s.senders)} pessoa(s)`],
    ['Período', `${dateTime(s.firstAt)} a ${dateTime(s.lastAt)}`],
    ['Ordem da data usada', dateOrderLabels[s.dateOrder]],
    ['Anexos', `${integer(s.attachments)}: ${integer(s.filesInExport)} com arquivo, ${integer(s.filesMissing)} sem arquivo no .zip, ${integer(s.filesOmitted)} com mídia oculta`],
    ['Linhas ignoradas', `${integer(s.systemLines)} aviso(s) do WhatsApp${s.skippedLines ? `, ${integer(s.skippedLines)} não reconhecida(s)` : ''}`],
  ]
  if (!s.dryRun) rows.push(['Resultado', `${integer(s.stored)} nova(s), ${integer(s.duplicates)} já importada(s), ${integer(s.filesSaved)} arquivo(s) gravado(s)`])
  return <div className="export-summary">
    <div className="integration-env">{rows.map(([label, value]) => <div key={label}><span>{label}</span><strong>{value}</strong></div>)}</div>
    {s.filesOmitted > 0 && <p className="export-warning">{s.filesInExport === 0 ? 'A conversa foi exportada sem mídia.' : `${integer(s.filesOmitted)} anexo(s) aparecem como "mídia oculta": o celular que exportou não tinha o arquivo baixado.`} Para ter os comprovantes como evidência, exporte com <strong>Anexar mídia</strong> de um celular que tenha os arquivos.</p>}
    {s.skippedSamples.length > 0 && <ul className="deliveries">{s.skippedSamples.map(line => <li key={line} className="missing">{line}</li>)}</ul>}
  </div>
}

function IntegrationCard({ integration, onSaved, onExpired }) {
  const initial = () => Object.fromEntries(integration.fields.map(f => [f.name, ['PHONE_LIST', 'GROUP_LIST', 'CHAT_LIST'].includes(f.type) ? f.value.split(',').filter(Boolean).join('\n') : f.value]))
  const [values, setValues] = useState(initial)
  const [status, setStatus] = useState({ busy: false, message: '', error: '' })
  useEffect(() => { setValues(initial()) }, [integration])
  const set = (name, value) => setValues(v => ({ ...v, [name]: value }))

  async function save(event) {
    event.preventDefault()
    setStatus({ busy: true, message: '', error: '' })
    try {
      onSaved(await readJson(`/api/integrations/${integration.key}`, { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(values) }))
      setStatus({ busy: false, message: 'Configuração salva.', error: '' })
    } catch (e) { e instanceof Unauthorized ? onExpired() : setStatus({ busy: false, message: '', error: e.message }) }
  }

  function input(field) {
    const value = values[field.name] ?? ''
    if (field.type === 'BOOLEAN') return <label className="switch"><input type="checkbox" checked={value === 'true'} onChange={e => set(field.name, String(e.target.checked))}/> {value === 'true' ? 'Ligado' : 'Desligado'}</label>
    if (field.type === 'GROUP_LIST') return <GroupPicker value={value} onChange={v => set(field.name, v)} onExpired={onExpired}/>
    if (field.type === 'CHAT_LIST') return <TelegramChatPicker value={value} onChange={v => set(field.name, v)} onExpired={onExpired}/>
    if (field.type === 'PHONE_LIST') return <textarea rows="3" value={value} onChange={e => set(field.name, e.target.value)} placeholder="5591999990000"/>
    if (field.type === 'STATUS_LIST') {
      const selected = value.split(',').filter(Boolean)
      const toggle = status => set(field.name, field.options.filter(o => o === status ? !selected.includes(o) : selected.includes(o)).join(','))
      return <div className="status-options">{field.options.map(o => <label key={o}><input type="checkbox" checked={selected.includes(o)} onChange={() => toggle(o)}/> {statusLabels[o]}</label>)}</div>
    }
    return <input value={value} inputMode={field.type === 'PHONE' ? 'numeric' : undefined} placeholder={field.type === 'PHONE' ? '5591999990000' : ''} onChange={e => set(field.name, e.target.value)}/>
  }

  return <section className="panel integration">
    <div className="panel-head"><div><h2>{integration.label}</h2><p>{integration.description}</p></div></div>
    <div className="integration-env">{integration.environment.map(env => <div key={env.envName}><span>{env.label}</span><code>{env.envName}</code><strong className={env.configured ? 'ok' : 'missing'}>{env.secret ? (env.configured ? 'Configurada' : 'Ausente no .env') : (env.value || 'Ausente no .env')}</strong></div>)}</div>
    <form className="integration-form" onSubmit={save}>
      {integration.fields.map(field => <div className="integration-field" key={field.name}>
        <div className="integration-label"><span>{field.label}</span><span className={`source source-${field.source === '.env' ? 'env' : field.source === 'tela' ? 'screen' : 'default'}`} title={`Variável ${field.envName}`}>{sourceLabels[field.source]}</span></div>
        {input(field)}
        <small>{field.help}</small>
      </div>)}
      {status.error && <div className="error" role="alert">{status.error}</div>}
      <div className="integration-actions">{status.message && <span className="saved">{status.message}</span>}<button type="submit" className="primary" disabled={status.busy}>{status.busy ? 'Salvando...' : 'Salvar'}</button></div>
    </form>
    {integration.key === 'evolution' && <EvolutionConnection onExpired={onExpired}/>}
    {integration.key === 'telegram' && <TelegramConnection onExpired={onExpired}/>}
  </section>
}

function GroupPicker({ value, onChange, onExpired }) {
  const [groups, setGroups] = useState(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const selected = value.split(/[\s,;]+/).filter(Boolean)
  async function load() {
    setBusy(true); setError('')
    try { setGroups(await readJson('/api/integrations/evolution/groups')) }
    catch (e) { e instanceof Unauthorized ? onExpired() : setError(e.message) }
    finally { setBusy(false) }
  }
  const toggle = id => onChange((selected.includes(id) ? selected.filter(s => s !== id) : [...selected, id]).join('\n'))
  return <div className="groups">
    <textarea rows="3" value={value} onChange={e => onChange(e.target.value)} placeholder="120363000000000000@g.us"/>
    <div className="groups-actions">
      <button type="button" className="secondary" disabled={busy} onClick={load}>{busy ? 'Buscando...' : groups ? 'Atualizar grupos' : 'Buscar grupos'}</button>
      {groups && <small>{groups.length ? `${groups.length} grupo(s) do WhatsApp conectado. Marque os que recebem mensagens.` : 'O WhatsApp conectado não participa de nenhum grupo.'}</small>}
    </div>
    {error && <div className="error" role="alert">{error}</div>}
    {groups?.length > 0 && <div className="group-options">{groups.map(g => <label key={g.id}>
      <input type="checkbox" checked={selected.includes(g.id)} onChange={() => toggle(g.id)}/>
      <span><strong>{g.subject || 'Sem nome'}</strong> <code>{g.id}</code>{g.size ? ` · ${g.size} participantes` : ''}{g.announce ? ' · só administradores enviam' : ''}</span>
    </label>)}</div>}
  </div>
}

const chatTypes = { private: 'conversa privada', group: 'grupo', supergroup: 'grupo', channel: 'canal' }

function TelegramChatPicker({ value, onChange, onExpired }) {
  const [chats, setChats] = useState(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const selected = value.split(/[\s,;]+/).filter(Boolean)
  async function load() {
    setBusy(true); setError('')
    try { setChats(await readJson('/api/integrations/telegram/chats')) }
    catch (e) { e instanceof Unauthorized ? onExpired() : setError(e.message) }
    finally { setBusy(false) }
  }
  const toggle = id => onChange((selected.includes(id) ? selected.filter(s => s !== id) : [...selected, id]).join('\n'))
  return <div className="groups">
    <textarea rows="3" value={value} onChange={e => onChange(e.target.value)} placeholder="-1001234567890"/>
    <div className="groups-actions">
      <button type="button" className="secondary" disabled={busy} onClick={load}>{busy ? 'Buscando...' : chats ? 'Atualizar conversas' : 'Buscar conversas'}</button>
      {chats && <small>{chats.length ? `${chats.length} conversa(s) vista(s) pelo bot nas últimas 24 horas. Marque as que recebem mensagens.` : 'Nenhuma conversa recente. Adicione o bot a um grupo ou mande /start a ele e busque de novo.'}</small>}
    </div>
    {error && <div className="error" role="alert">{error}</div>}
    {chats?.length > 0 && <div className="group-options">{chats.map(c => <label key={c.id}>
      <input type="checkbox" checked={selected.includes(c.id)} onChange={() => toggle(c.id)}/>
      <span><strong>{c.title || 'Sem nome'}</strong> <code>{c.id}</code> · {chatTypes[c.type] || c.type}</span>
    </label>)}</div>}
  </div>
}

function TelegramConnection({ onExpired }) {
  const [bot, setBot] = useState(null)
  const [deliveries, setDeliveries] = useState(null)
  const [busy, setBusy] = useState('')
  const [error, setError] = useState('')
  async function call(action, url, method = 'GET') {
    setBusy(action); setError('')
    try {
      const result = await readJson(url, { method })
      if (action === 'test') setDeliveries(result)
      else setBot(result)
    } catch (e) {
      if (e instanceof Unauthorized) onExpired()
      else { if (action === 'bot') setBot(null); setError(e.message) }
    }
    finally { setBusy('') }
  }
  useEffect(() => { call('bot', '/api/integrations/telegram/bot') }, [])
  return <div className="evolution">
    <div className="integration-label"><span>Bot do Telegram</span><span className={`badge ${bot ? 'badge-paid' : 'badge-awaiting_approval'}`}>{bot ? 'Conectado' : 'Sem conexão'}</span></div>
    {bot && <p><strong>{bot.name}</strong> · <a href={`https://t.me/${bot.username}`} target="_blank" rel="noreferrer">@{bot.username}</a>. Adicione o bot aos grupos que devem receber avisos.</p>}
    {error && <div className="error" role="alert">{error}</div>}
    <div className="evolution-actions">
      <button type="button" className="secondary" disabled={!!busy} onClick={() => call('bot', '/api/integrations/telegram/bot')}>{busy === 'bot' ? 'Verificando...' : 'Verificar bot'}</button>
      <button type="button" className="primary" disabled={!!busy} onClick={() => call('test', '/api/integrations/telegram/test', 'POST')}>{busy === 'test' ? 'Enviando...' : 'Enviar mensagem de teste'}</button>
    </div>
    {deliveries && <ul className="deliveries">{deliveries.map(d => <li key={d.number} className={d.sent ? 'ok' : 'missing'}>{d.number}: {d.sent ? 'enviada' : `falhou (${d.error})`}</li>)}</ul>}
  </div>
}

function EvolutionConnection({ onExpired }) {
  const [connection, setConnection] = useState(null)
  const [deliveries, setDeliveries] = useState(null)
  const [busy, setBusy] = useState('')
  const [error, setError] = useState('')
  async function call(action, url, method = 'GET') {
    setBusy(action); setError('')
    try {
      const result = await readJson(url, { method })
      if (action === 'test') setDeliveries(result)
      else setConnection(result)
    } catch (e) { e instanceof Unauthorized ? onExpired() : setError(e.message) }
    finally { setBusy('') }
  }
  useEffect(() => { call('state', '/api/integrations/evolution/connection') }, [])
  const state = connection?.state
  return <div className="evolution">
    <div className="integration-label"><span>Conexão do WhatsApp</span>{connection && <span className={`badge ${state === 'open' ? 'badge-paid' : 'badge-awaiting_approval'}`}>{connectionLabels[state] || state}</span>}</div>
    {connection?.pairingCode && <div className="pairing"><div><small>No celular: WhatsApp → Dispositivos conectados → Conectar com número de telefone. Digite:</small><strong>{connection.pairingCode}</strong></div>{connection.qrBase64 && <img src={connection.qrBase64} alt="QR Code para conectar o WhatsApp"/>}</div>}
    {connection && !connection.pairingCode && connection.qrBase64 && <div className="pairing"><small>Escaneie o QR Code em WhatsApp → Dispositivos conectados.</small><img src={connection.qrBase64} alt="QR Code para conectar o WhatsApp"/></div>}
    {error && <div className="error" role="alert">{error}</div>}
    <div className="evolution-actions">
      <button type="button" className="secondary" disabled={!!busy} onClick={() => call('state', '/api/integrations/evolution/connection')}>{busy === 'state' ? 'Verificando...' : 'Verificar conexão'}</button>
      {state !== 'open' && <button type="button" className="secondary" disabled={!!busy} onClick={() => call('connect', '/api/integrations/evolution/connect', 'POST')}>{busy === 'connect' ? 'Gerando...' : 'Conectar / gerar código'}</button>}
      {state === 'open' && <button type="button" className="secondary" disabled={!!busy} onClick={() => call('logout', '/api/integrations/evolution/logout', 'POST')}>Desconectar</button>}
      <button type="button" className="primary" disabled={!!busy} onClick={() => call('test', '/api/integrations/evolution/test', 'POST')}>{busy === 'test' ? 'Enviando...' : 'Enviar mensagem de teste'}</button>
    </div>
    {deliveries && <ul className="deliveries">{deliveries.map(d => <li key={d.number} className={d.sent ? 'ok' : 'missing'}>{d.number}: {d.sent ? 'enviada' : `falhou (${d.error})`}</li>)}</ul>}
  </div>
}

function Metric({ label, value, detail, icon, tone, loading }) {
  return <div className="metric"><div className={`metric-icon ${tone}`}><Icon name={icon} size={21}/></div><div className="metric-label">{label}</div><div className="metric-value">{loading ? '—' : value ?? '—'}</div><div className="metric-detail">{detail}</div></div>
}

createRoot(document.getElementById('root')).render(<Root />)
