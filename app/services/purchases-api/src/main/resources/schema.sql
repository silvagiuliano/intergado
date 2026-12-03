PRAGMA journal_mode=WAL;

CREATE TABLE IF NOT EXISTS purchase_requests (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  title TEXT NOT NULL CHECK (length(title) <= 160),
  farm TEXT NOT NULL CHECK (length(farm) <= 100),
  category TEXT NOT NULL CHECK (length(category) <= 80),
  requester TEXT NOT NULL CHECK (length(requester) <= 100),
  supplier TEXT CHECK (supplier IS NULL OR length(supplier) <= 120),
  amount NUMERIC NOT NULL DEFAULT 0 CHECK (amount >= 0),
  status TEXT NOT NULL CHECK (status IN ('RECEIVED','QUOTING','AWAITING_APPROVAL','APPROVED','ORDERED','DELIVERED','PAID')),
  requested_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  demo INTEGER NOT NULL DEFAULT 0 CHECK (demo IN (0,1))
);

CREATE INDEX IF NOT EXISTS idx_purchase_requests_status ON purchase_requests(status);
CREATE INDEX IF NOT EXISTS idx_purchase_requests_requested_at ON purchase_requests(requested_at DESC);

CREATE TABLE IF NOT EXISTS farms (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  name TEXT NOT NULL UNIQUE CHECK (length(name) <= 100),
  balance_date TEXT NOT NULL,
  herd_balance INTEGER NOT NULL CHECK (herd_balance >= 0),
  adepara_balance INTEGER NOT NULL CHECK (adepara_balance >= 0),
  sources TEXT NOT NULL DEFAULT '',
  demo INTEGER NOT NULL DEFAULT 0 CHECK (demo IN (0,1))
);

-- Bases antigas recebem as colunas novas em UserService.migrate().
CREATE TABLE IF NOT EXISTS users (
  email TEXT PRIMARY KEY CHECK (length(email) <= 254),
  active INTEGER NOT NULL DEFAULT 1 CHECK (active IN (0,1)),
  created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  role TEXT NOT NULL DEFAULT 'LEITOR' CHECK (role IN ('LEITOR','OPERADOR','ADMIN')),
  name TEXT CHECK (name IS NULL OR length(name) <= 100),
  created_by TEXT,
  updated_at TEXT,
  updated_by TEXT,
  last_login_at TEXT
);

CREATE TABLE IF NOT EXISTS login_codes (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  email TEXT NOT NULL REFERENCES users(email),
  code_hash TEXT NOT NULL,
  attempts INTEGER NOT NULL DEFAULT 0,
  created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  expires_at TEXT NOT NULL,
  used_at TEXT
);

CREATE INDEX IF NOT EXISTS idx_login_codes_email ON login_codes(email, created_at DESC);

CREATE TABLE IF NOT EXISTS sessions (
  token_hash TEXT PRIMARY KEY,
  email TEXT NOT NULL REFERENCES users(email),
  created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  expires_at TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_sessions_email ON sessions(email);

CREATE TABLE IF NOT EXISTS integration_settings (
  integration TEXT NOT NULL,
  name TEXT NOT NULL,
  value TEXT NOT NULL CHECK (length(value) <= 2000),
  updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  updated_by TEXT,
  PRIMARY KEY (integration, name)
);

-- Entrada de mensagens (docs/PLANO_FLUXO_PAGAMENTO.md). Só conversas autorizadas são gravadas.
CREATE TABLE IF NOT EXISTS authorized_chats (
  connector TEXT NOT NULL CHECK (length(connector) <= 40),
  chat_id TEXT NOT NULL CHECK (length(chat_id) <= 200),
  name TEXT CHECK (name IS NULL OR length(name) <= 120),
  active INTEGER NOT NULL DEFAULT 1 CHECK (active IN (0,1)),
  created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  updated_by TEXT,
  PRIMARY KEY (connector, chat_id)
);

-- Um registro por evento recebido (nova, edição, exclusão); nunca é alterado.
-- dedupe_key faz a reentrega técnica do mesmo evento cair no registro já existente.
CREATE TABLE IF NOT EXISTS message_events (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  connector TEXT NOT NULL,
  account TEXT NOT NULL,
  chat_id TEXT NOT NULL,
  external_id TEXT NOT NULL,
  event_type TEXT NOT NULL CHECK (event_type IN ('NEW','EDIT','DELETE')),
  dedupe_key TEXT NOT NULL,
  sender TEXT NOT NULL,
  sender_name TEXT,
  original_author TEXT,
  forwarded INTEGER NOT NULL DEFAULT 0 CHECK (forwarded IN (0,1)),
  quoted_external_id TEXT,
  message_at TEXT NOT NULL,
  captured_at TEXT NOT NULL,
  received_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  text TEXT,
  raw_json TEXT,
  UNIQUE (connector, account, chat_id, external_id, dedupe_key)
);

CREATE INDEX IF NOT EXISTS idx_message_events_chat ON message_events(chat_id, message_at DESC);

CREATE TABLE IF NOT EXISTS attachments (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  message_event_id INTEGER NOT NULL REFERENCES message_events(id),
  position INTEGER NOT NULL,
  kind TEXT NOT NULL CHECK (kind IN ('IMAGE','AUDIO','VIDEO','DOCUMENT','STICKER','OTHER')),
  mime_type TEXT,
  file_name TEXT,
  size_bytes INTEGER CHECK (size_bytes IS NULL OR size_bytes >= 0),
  media_ref TEXT,
  sha256 TEXT,
  status TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','AVAILABLE','FAILED')),
  storage_path TEXT,
  error TEXT,
  -- Download pelo conector: tentativas feitas e quando tentar de novo. FAILED volta a PENDING pela rota de nova tentativa.
  attempts INTEGER NOT NULL DEFAULT 0,
  next_attempt_at TEXT,
  transcription TEXT,
  updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  UNIQUE (message_event_id, position)
);

CREATE INDEX IF NOT EXISTS idx_attachments_pending ON attachments(status, next_attempt_at);

-- Casos (etapa 3 do plano). A situação é calculada da versão atual; decisões e revisões entram na etapa 4.
CREATE TABLE IF NOT EXISTS cases (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  type TEXT NOT NULL CHECK (type IN ('PAYMENT','HERD','PURCHASE')),
  assignee TEXT,
  current_version INTEGER NOT NULL DEFAULT 1,
  created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  created_by TEXT NOT NULL,
  updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  updated_by TEXT
);

-- Nunca é alterada: cada correção acrescenta uma versão.
CREATE TABLE IF NOT EXISTS case_versions (
  case_id INTEGER NOT NULL REFERENCES cases(id),
  version INTEGER NOT NULL,
  fields_json TEXT NOT NULL,
  reason TEXT NOT NULL,
  created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  created_by TEXT NOT NULL,
  PRIMARY KEY (case_id, version)
);

-- Evidência do caso. O vínculo vale para a mensagem (edições e exclusões do mesmo ID externo vêm junto).
-- Desvincular preenche unlinked_*; a linha fica como histórico.
CREATE TABLE IF NOT EXISTS case_messages (
  case_id INTEGER NOT NULL REFERENCES cases(id),
  message_event_id INTEGER NOT NULL REFERENCES message_events(id),
  linked_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  linked_by TEXT NOT NULL,
  unlinked_at TEXT,
  unlinked_by TEXT,
  PRIMARY KEY (case_id, message_event_id)
);

CREATE INDEX IF NOT EXISTS idx_case_messages_event ON case_messages(message_event_id);
CREATE INDEX IF NOT EXISTS idx_message_events_key ON message_events(connector, account, chat_id, external_id);

-- Matriz de alçadas (etapa 4). Uma linha por regra; a mesma pessoa (telefone) pode ter várias.
-- Enquanto a equipe não validar a matriz, ela só gera aviso na decisão; não bloqueia.
CREATE TABLE IF NOT EXISTS approvers (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  name TEXT NOT NULL CHECK (length(name) <= 100),
  phone TEXT CHECK (phone IS NULL OR length(phone) <= 20),
  email TEXT CHECK (email IS NULL OR length(email) <= 254),
  case_type TEXT NOT NULL CHECK (case_type IN ('PAYMENT','HERD','PURCHASE')),
  scope TEXT CHECK (scope IS NULL OR length(scope) <= 200),
  max_amount TEXT,
  active INTEGER NOT NULL DEFAULT 1 CHECK (active IN (0,1)),
  created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  updated_by TEXT
);

-- Decisão de negócio sobre uma versão do caso. Nunca é alterada: cancelar é uma decisão nova.
-- competence é o resultado da conferência com a matriz no momento do registro.
CREATE TABLE IF NOT EXISTS decisions (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  case_id INTEGER NOT NULL REFERENCES cases(id),
  version INTEGER NOT NULL,
  action TEXT NOT NULL,
  result TEXT NOT NULL CHECK (result IN ('APPROVED','REFUSED','CANCELLED')),
  author_name TEXT NOT NULL,
  author_phone TEXT,
  approver_id INTEGER REFERENCES approvers(id),
  competence TEXT NOT NULL CHECK (competence IN ('MATCH','NO_MATCH','NO_MATRIX')),
  competence_note TEXT,
  evidence_message_id INTEGER REFERENCES message_events(id),
  decided_at TEXT NOT NULL,
  note TEXT,
  recorded_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  recorded_by TEXT NOT NULL
);

-- Revisão do registro: quem conferiu campos e evidências de uma versão.
CREATE TABLE IF NOT EXISTS reviews (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  case_id INTEGER NOT NULL REFERENCES cases(id),
  version INTEGER NOT NULL,
  reviewed_by TEXT NOT NULL,
  reviewed_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  note TEXT,
  UNIQUE (case_id, version)
);

CREATE INDEX IF NOT EXISTS idx_decisions_case ON decisions(case_id, id);

-- Pergunta enviada pelo WhatsApp a partir do caso (etapa 5). external_id é o ID da mensagem devolvido pelo conector:
-- a resposta que citar essa mensagem é vinculada ao caso e fica como candidata a decisão até alguém registrar.
CREATE TABLE IF NOT EXISTS case_questions (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  case_id INTEGER NOT NULL REFERENCES cases(id),
  version INTEGER NOT NULL,
  connector TEXT NOT NULL,
  chat_id TEXT NOT NULL,
  external_id TEXT NOT NULL,
  text TEXT NOT NULL,
  sent_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  sent_by TEXT NOT NULL,
  UNIQUE (connector, chat_id, external_id)
);

CREATE INDEX IF NOT EXISTS idx_case_questions_case ON case_questions(case_id, id);
CREATE INDEX IF NOT EXISTS idx_message_events_quoted ON message_events(connector, chat_id, quoted_external_id);

-- Sinal de duplicidade (etapa 6): calculado pelo sha256 dos anexos vinculados, nunca gravado. Aqui fica só a conferência
-- de quem olhou o sinal. other_case_id igual a case_id quer dizer o mesmo arquivo enviado mais de uma vez no mesmo caso.
CREATE TABLE IF NOT EXISTS flag_reviews (
  case_id INTEGER NOT NULL REFERENCES cases(id),
  sha256 TEXT NOT NULL,
  other_case_id INTEGER NOT NULL REFERENCES cases(id),
  note TEXT NOT NULL,
  reviewed_by TEXT NOT NULL,
  reviewed_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  PRIMARY KEY (case_id, sha256, other_case_id)
);

CREATE INDEX IF NOT EXISTS idx_attachments_sha256 ON attachments(sha256);

-- Execução financeira (etapa 6): lançado, pago, baixado e conciliado, sem ordem obrigatória. Cada registro tem
-- responsável e evidência (mensagem vinculada ou referência). Não é apagado: desfazer preenche voided_*.
CREATE TABLE IF NOT EXISTS execution_events (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  case_id INTEGER NOT NULL REFERENCES cases(id),
  version INTEGER NOT NULL,
  kind TEXT NOT NULL CHECK (kind IN ('LAUNCHED','PAID','WRITTEN_OFF','RECONCILED')),
  occurred_on TEXT NOT NULL,
  responsible TEXT NOT NULL CHECK (length(responsible) <= 100),
  reference TEXT CHECK (reference IS NULL OR length(reference) <= 200),
  evidence_message_id INTEGER REFERENCES message_events(id),
  note TEXT CHECK (note IS NULL OR length(note) <= 500),
  recorded_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  recorded_by TEXT NOT NULL,
  voided_at TEXT,
  voided_by TEXT,
  void_reason TEXT,
  CHECK (evidence_message_id IS NOT NULL OR reference IS NOT NULL)
);

CREATE INDEX IF NOT EXISTS idx_execution_events_case ON execution_events(case_id, id);
