package pt.alinha.externalsurface.api

/**
 * How to fix a failed check, in plain European Portuguese (what / why / how). Deterministic text, never generated:
 * the same check always gives the same guide. Shown next to a failing check and wherever a consumer shows its evidence.
 */
data class Remediation(val what: String, val why: String, val how: String)

/** The guide of each check of this provider, by check id (`SurfaceEvidence.check`). */
object RemediationGuide {
    private const val ASK_HOST = "Peça a quem gere o site ou o alojamento (o fornecedor) para fazer esta alteração."
    private const val ASK_DNS = "No sítio onde gere o domínio (o registo DNS), ou através de quem o gere por si, "

    private fun header(name: String, why: String, how: String) = Remediation(
        what = "O site não envia o cabeçalho de segurança $name.",
        why = why,
        how = "$how $ASK_HOST",
    )

    private val GUIDES: Map<String, Remediation> = mapOf(
        "tls_version" to Remediation(
            what = "O site não aceita uma versão atual da ligação cifrada (TLS 1.2 ou 1.3).",
            why = "Sem cifra atual, o que os visitantes enviam pode ser lido ou alterado por terceiros.",
            how = "Ative TLS 1.2 e 1.3 na configuração do servidor ou do alojamento. $ASK_HOST",
        ),
        "tls_legacy" to Remediation(
            what = "O site ainda aceita versões antigas da ligação cifrada (TLS 1.0 ou 1.1).",
            why = "Essas versões têm falhas conhecidas e já não protegem os visitantes.",
            how = "Desative TLS 1.0 e 1.1 na configuração do servidor. $ASK_HOST",
        ),
        "tls_certificate" to Remediation(
            what = "O certificado do site é inválido, não corresponde ao endereço ou está a caducar.",
            why = "Os navegadores mostram um aviso de perigo e os visitantes deixam de confiar no site.",
            how = "Renove ou reemita o certificado para todos os endereços do site e ative a renovação automática. $ASK_HOST",
        ),
        "https_redirect" to Remediation(
            what = "Quem escreve o endereço sem “https” fica na versão sem cifra do site.",
            why = "Na versão sem cifra, o que o visitante vê e envia pode ser interceptado.",
            how = "Configure o servidor para redirecionar todo o tráfego http para https. $ASK_HOST",
        ),
        "hsts" to header(
            "Strict-Transport-Security (HSTS)",
            "Sem ele, o navegador pode voltar a usar a ligação sem cifra e ser enganado por um atacante.",
            "Envie o cabeçalho Strict-Transport-Security com um prazo longo (por exemplo, max-age=31536000).",
        ),
        "csp" to header(
            "Content-Security-Policy",
            "Sem ele, o site não limita o que carrega, o que facilita ataques que injetam código nas páginas.",
            "Defina uma política que permita apenas os conteúdos de que o site precisa.",
        ),
        "content_type_options" to header(
            "X-Content-Type-Options",
            "Sem ele, o navegador pode tratar um ficheiro como outro tipo e executá-lo.",
            "Envie o cabeçalho X-Content-Type-Options com o valor nosniff.",
        ),
        "frame_protection" to header(
            "de proteção contra páginas embutidas (X-Frame-Options ou frame-ancestors)",
            "Sem ele, outro site pode mostrar este por baixo de botões falsos para enganar os visitantes.",
            "Envie X-Frame-Options: DENY (ou SAMEORIGIN), ou a regra frame-ancestors na política de segurança.",
        ),
        "referrer_policy" to header(
            "Referrer-Policy",
            "Sem ele, os endereços das páginas visitadas podem ser enviados a outros sites.",
            "Envie o cabeçalho Referrer-Policy com um valor restritivo, como strict-origin-when-cross-origin.",
        ),
        "security_txt" to Remediation(
            what = "O site não publica um ficheiro security.txt.",
            why = "Quem encontrar uma falha de segurança não sabe a quem a comunicar.",
            how = "Publique o ficheiro em /.well-known/security.txt com um contacto (Contact) e uma data de validade (Expires). $ASK_HOST",
        ),
        "spf" to Remediation(
            what = "O domínio não diz que servidores podem enviar email em seu nome (SPF).",
            why = "Sem isto, é fácil fazer-se passar pela organização em emails falsos.",
            how = ASK_DNS + "crie um registo TXT com a lista dos servidores autorizados, terminando em “-all” ou “~all”.",
        ),
        "dkim" to Remediation(
            what = "Os emails do domínio não levam assinatura que prove a sua origem (DKIM).",
            why = "Sem assinatura, o destinatário não consegue confirmar que o email é mesmo da organização.",
            how = "Ative a assinatura DKIM no serviço de email e publique no DNS o registo que esse serviço indicar. $ASK_DNS" +
                "publique o registo que o serviço de email indicar.",
        ),
        "dmarc" to Remediation(
            what = "O domínio não tem política DMARC, ou esta não manda recusar o email falso.",
            why = "Sem DMARC, os emails que fingem vir da organização chegam à caixa de entrada das pessoas.",
            how = ASK_DNS + "crie o registo TXT _dmarc, começando por p=none para observar e passando depois a p=quarantine ou p=reject.",
        ),
        "mta_sts" to Remediation(
            what = "O domínio não obriga a que o email que recebe viaje cifrado (MTA-STS).",
            why = "Sem isto, o email recebido pode ser lido por terceiros durante o percurso.",
            how = "Publique a política MTA-STS no endereço mta-sts do domínio e o registo TXT _mta-sts no DNS. " +
                "Peça ao fornecedor do email as instruções para o seu serviço.",
        ),
        "caa" to Remediation(
            what = "O domínio não limita que entidades podem emitir certificados para ele (CAA).",
            why = "É uma recomendação: dificulta que alguém obtenha um certificado falso para o domínio.",
            how = ASK_DNS + "crie um registo CAA com a entidade que usa para os certificados.",
        ),
        "dnssec" to Remediation(
            what = "O domínio não tem DNSSEC ativo.",
            why = "É uma recomendação: protege contra respostas DNS falsificadas que levam os visitantes a sites falsos.",
            how = "Ative o DNSSEC no registo do domínio, se o fornecedor o oferecer, e publique a chave que ele indicar.",
        ),
    )

    fun forCheck(check: String): Remediation? = GUIDES[check]
}
