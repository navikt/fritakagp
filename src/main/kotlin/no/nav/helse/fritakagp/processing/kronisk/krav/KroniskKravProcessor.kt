package no.nav.helse.fritakagp.processing.kronisk.krav

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import kotlinx.coroutines.runBlocking
import no.nav.hag.utils.bakgrunnsjobb.Bakgrunnsjobb
import no.nav.hag.utils.bakgrunnsjobb.BakgrunnsjobbProsesserer
import no.nav.hag.utils.bakgrunnsjobb.BakgrunnsjobbRepository
import no.nav.helse.fritakagp.KroniskKravMetrics
import no.nav.helse.fritakagp.db.KroniskKravRepository
import no.nav.helse.fritakagp.domain.KroniskKrav
import no.nav.helse.fritakagp.domain.generereKroniskKravBeskrivelse
import no.nav.helse.fritakagp.integration.IBrregService
import no.nav.helse.fritakagp.integration.PdlService
import no.nav.helse.fritakagp.integration.arbeidsgiver.OPPGAVETYPE_FORDELINGSOPPGAVE
import no.nav.helse.fritakagp.integration.arbeidsgiver.OppgaveKlient
import no.nav.helse.fritakagp.integration.arbeidsgiver.OpprettOppgaveRequest
import no.nav.helse.fritakagp.integration.gcp.BucketStorage
import no.nav.helse.fritakagp.processing.brukernotifikasjon.BrukernotifikasjonJobbdata
import no.nav.helse.fritakagp.processing.brukernotifikasjon.BrukernotifikasjonJobbdata.NotifikasjonsType.Oppretting
import no.nav.helse.fritakagp.processing.brukernotifikasjon.BrukernotifikasjonJobbdata.SkjemaType
import no.nav.helse.fritakagp.processing.brukernotifikasjon.BrukernotifikasjonProcessorNy
import no.nav.helsearbeidsgiver.dokarkiv.DokArkivClient
import no.nav.helsearbeidsgiver.dokarkiv.domene.Avsender
import no.nav.helsearbeidsgiver.dokarkiv.domene.Dokument
import no.nav.helsearbeidsgiver.dokarkiv.domene.DokumentVariant
import no.nav.helsearbeidsgiver.dokarkiv.domene.GjelderPerson
import no.nav.helsearbeidsgiver.dokarkiv.domene.Kanal
import no.nav.helsearbeidsgiver.utils.log.logger
import java.time.LocalDate
import java.util.Base64
import java.util.UUID

class KroniskKravProcessor(
    private val kroniskKravRepo: KroniskKravRepository,
    private val dokarkivKlient: DokArkivClient,
    private val oppgaveKlient: OppgaveKlient,
    private val pdlService: PdlService,
    private val bakgrunnsjobbRepo: BakgrunnsjobbRepository,
    private val pdfGenerator: KroniskKravPDFGenerator,
    private val om: ObjectMapper,
    private val bucketStorage: BucketStorage,
    private val brregService: IBrregService,
) : BakgrunnsjobbProsesserer {
    companion object {
        const val JOB_TYPE = "kronisk-krav-formidling"
        const val BREVKODE = "krav_om_fritak_fra_agp_kronisk"
        const val DOKUMENTASJON_BREVKODE = "krav_om_fritak_fra_agp_dokumentasjon"
    }

    override val type: String get() = JOB_TYPE

    val digitalKravBehandingsType = "ae0121"
    val fritakAGPBehandingsTema = "ab0200"

    private val logger = this.logger()

    /**
     * Prosesserer et kroniskkrav; journalfører kravet og oppretter en oppgave for saksbehandler.
     * Jobbdataene forventes å være en UUID for et krav som skal prosesseres.
     */
    override fun prosesser(jobb: Bakgrunnsjobb) {
        val krav = getOrThrow(jobb)
        logger.info("Prosesserer krav ${krav.id}")

        try {
            if (krav.virksomhetsnavn == null) {
                runBlocking {
                    krav.virksomhetsnavn = brregService.hentOrganisasjonNavn(krav.virksomhetsnummer)
                    logger.info("Slo opp virksomhet")
                }
            }
            if (krav.journalpostId == null) {
                krav.journalpostId = journalfør(krav)
                KroniskKravMetrics.tellJournalfoert()
            }

            bucketStorage.deleteDoc(krav.id)
            logger.info("Slettet eventuelle vedlegg")

            if (krav.oppgaveId == null) {
                krav.oppgaveId = opprettOppgave(krav)
                logger.info("Oppgave opprettet med id ${krav.oppgaveId}")
                KroniskKravMetrics.tellOppgaveOpprettet()
            }
            bakgrunnsjobbRepo.save(
                Bakgrunnsjobb(
                    maksAntallForsoek = 10,
                    data = om.writeValueAsString(BrukernotifikasjonJobbdata(krav.id, krav.identitetsnummer, krav.virksomhetsnavn, SkjemaType.KroniskKrav, Oppretting)),
                    type = BrukernotifikasjonProcessorNy.JOB_TYPE,
                ),
            )
        } finally {
            updateAndLogOnFailure(krav)
        }
    }

    private fun getOrThrow(jobb: Bakgrunnsjobb): KroniskKrav {
        val jobbData = om.readValue<JobbData>(jobb.data)
        val krav = kroniskKravRepo.getById(jobbData.id)
        requireNotNull(krav) { "Jobben indikerte et krav med id ${jobb.data} men den kunne ikke finnes" }
        return krav
    }

    /**
     * Når vi gir opp, opprette en fordelingsoppgave til saksbehandler
     */
    override fun stoppet(jobb: Bakgrunnsjobb) {
        val krav = getOrThrow(jobb)
        val oppgaveId = opprettFordelingsOppgave(krav)
        logger.warn("Jobben ${jobb.uuid} feilet permanent og resulterte i fordelingsoppgave $oppgaveId")
    }

    private fun updateAndLogOnFailure(krav: KroniskKrav) {
        try {
            kroniskKravRepo.update(krav)
        } catch (e: Exception) {
            throw RuntimeException("Feilet i å lagre ${krav.id} etter at en ekstern operasjon har blitt utført. JournalpostID: ${krav.journalpostId} OppgaveID: ${krav.oppgaveId}", e)
        }
    }

    fun journalfør(krav: KroniskKrav): String {
        val id =
            runBlocking {
                val journalpostId =
                    dokarkivKlient.opprettOgFerdigstillJournalpostInngaaende(
                        tittel = KroniskKrav.TITTEL,
                        gjelderPerson = GjelderPerson(krav.identitetsnummer),
                        avsender = Avsender.Organisasjon(krav.virksomhetsnummer, krav.virksomhetsnavn ?: "Ukjent arbeidsgiver"),
                        datoMottatt = krav.opprettet.toLocalDate(),
                        dokumenter = createDocuments(krav, KroniskKrav.TITTEL),
                        eksternReferanseId = krav.id.toString(),
                        callId = UUID.randomUUID().toString(),
                        kanal = Kanal.NAV_NO,
                    )
                logger.info("Journalført ${krav.id} med ref $journalpostId")
                return@runBlocking journalpostId.journalpostId
            }
        return id
    }

    private fun createDocuments(
        krav: KroniskKrav,
        journalfoeringsTittel: String,
    ): List<Dokument> {
        val base64EnkodetPdf = Base64.getEncoder().encodeToString(pdfGenerator.lagPDF(krav))
        val jsonOrginalDokument = Base64.getEncoder().encodeToString(om.writeValueAsBytes(krav))
        val dokumentListe =
            mutableListOf(
                Dokument(
                    dokumentVarianter =
                        listOf(
                            DokumentVariant(
                                fysiskDokument = base64EnkodetPdf,
                                filtype = "PDF",
                                variantFormat = "ARKIV",
                                filnavn = null,
                            ),
                            DokumentVariant(
                                filtype = "JSON",
                                fysiskDokument = jsonOrginalDokument,
                                variantFormat = "ORIGINAL",
                                filnavn = null,
                            ),
                        ),
                    brevkode = BREVKODE,
                    tittel = journalfoeringsTittel,
                ),
            )

        bucketStorage.getDocAsString(krav.id)?.let {
            dokumentListe.add(
                Dokument(
                    dokumentVarianter =
                        listOf(
                            DokumentVariant(
                                fysiskDokument = it.base64Data,
                                filtype = it.extension.uppercase(),
                                variantFormat = "ARKIV",
                                filnavn = null,
                            ),
                            DokumentVariant(
                                filtype = "JSON",
                                fysiskDokument = jsonOrginalDokument,
                                variantFormat = "ORIGINAL",
                                filnavn = null,
                            ),
                        ),
                    brevkode = DOKUMENTASJON_BREVKODE,
                    tittel = "Helsedokumentasjon",
                ),
            )
        }

        return dokumentListe
    }

    fun opprettOppgave(krav: KroniskKrav): String {
        val aktoerId = pdlService.hentAktoerId(krav.identitetsnummer)
        requireNotNull(aktoerId) { "Fant ikke AktørID for fnr i ${krav.id}" }
        logger.info("Fant aktørid")
        val beskrivelse = om.writeValueAsString(krav.toKravForOppgave())
        val oppgaveType = "ROB_BEH"
        val request =
            OpprettOppgaveRequest(
                aktoerId = aktoerId,
                journalpostId = krav.journalpostId,
                beskrivelse = beskrivelse,
                tema = "SYK",
                behandlingstype = digitalKravBehandingsType,
                oppgavetype = oppgaveType,
                behandlingstema = fritakAGPBehandingsTema,
                aktivDato = LocalDate.now(),
                fristFerdigstillelse = LocalDate.now().plusDays(7),
                prioritet = "NORM",
            )

        return runBlocking { oppgaveKlient.opprettOppgave(request, UUID.randomUUID().toString()).id.toString() }
    }

    fun opprettFordelingsOppgave(krav: KroniskKrav): String {
        val aktoerId = pdlService.hentAktoerId(krav.identitetsnummer)
        requireNotNull(aktoerId) { "Fant ikke AktørID for fnr i ${krav.id}" }

        val request =
            OpprettOppgaveRequest(
                aktoerId = aktoerId,
                journalpostId = krav.journalpostId,
                beskrivelse = generereKroniskKravBeskrivelse(krav, "Fordelingsoppgave for ${KroniskKrav.TITTEL}"),
                tema = "SYK",
                behandlingstype = digitalKravBehandingsType,
                oppgavetype = OPPGAVETYPE_FORDELINGSOPPGAVE,
                behandlingstema = fritakAGPBehandingsTema,
                aktivDato = LocalDate.now(),
                fristFerdigstillelse = LocalDate.now().plusDays(7),
                prioritet = "NORM",
            )

        return runBlocking { oppgaveKlient.opprettOppgave(request, UUID.randomUUID().toString()).id.toString() }
    }

    data class JobbData(
        val id: UUID,
    )
}
