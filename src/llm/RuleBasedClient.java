package llm;

import state.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic, zero-network rule-based fallback implementing LlmClient so ClauseClear
 * stays fully usable as an "Offline rule-based mode" when GEMINI_API_KEY is missing or Gemini fails.
 */
public final class RuleBasedClient implements LlmClient {

    public static final String MODEL_NAME = "offline-rule-based";

    private static final Pattern NUMBERED_HEADING = Pattern.compile("(?m)^\\s*\\d+[.)]\\s+(.+)$");
    private static final Pattern EXCERPT_LINE = Pattern.compile("(?s)Verbatim excerpt:\\s*\"(.*)\"\\s*\\nRound:");
    private static final Pattern CLAUSE_HEADING_LINE = Pattern.compile("(?m)^Clause\\s+\\d+:\\s+(.+)$");
    private static final Pattern ANALYST_RATING_LINE = Pattern.compile("(?m)^Analyst rating:\\s+(SAFE|CHECK|RISKY)");

    private static final Pattern EXIT_PENALTY = Pattern.compile(
        "exit penalty|training bond|liquidated damages|training compensation|pay\\s+(?:rs\\.?|inr|\\u20b9)?\\s*[\\d,]+|penalty.*leav|bond\\b|leaves?\\s+(?:early|for any reason|before completing)"
    );
    private static final Pattern NON_COMPETE = Pattern.compile(
        "non-?compete|shall not join|cannot join|not work for|freelance for|competitor|restraint of trade|exclusiv(?:e|ity)|any .* company"
    );
    private static final Pattern IP_GRAB = Pattern.compile(
        "personal project|personal laptop|hackathon|college project|outside working hours|weekends?.*belong|belong exclusively|intellectual property|all code|all rights.*assign|own(?:s|ership).*project"
    );
    private static final Pattern UNPAID_TERMINATION = Pattern.compile(
        "terminate.*without notice|without giving any reason|withhold.*stipend|unpaid stipend|without pay|forfeit.*stipend|termination without|no notice period"
    );
    private static final Pattern DELAYED_STIPEND = Pattern.compile(
        "delay(?:ed)?\\s*(?:stipend|payment)|within\\s+(?:45|60|90)\\s+days|after\\s+(?:45|60|90)\\s+days|upon completion.*paid|discretion.*stipend|subject to approval.*payment|unpaid\\s+internship|no stipend|without stipend|deferred payment"
    );
    private static final Pattern LONG_HOURS = Pattern.compile(
        "overtime|beyond\\s+\\d+\\s+hours|(?:10|11|12|14)\\s+hours|six\\s+days|6\\s+days|7\\s+days|seven\\s+days|sundays?|late[- ]night|on-?call|no extra pay|unpaid overtime|mandatory\\s+weekend|extended hours"
    );
    private static final Pattern POSITIVE_FAIR = Pattern.compile(
        "mentor(?:ship)?|completion certificate|weekly.*check-?in|learning|monthly stipend|bank transfer|by the \\d+(?:st|nd|rd|th)"
    );

    @Override
    public String modelName() {
        return MODEL_NAME;
    }

    @Override
    public String generate(String role, String systemPrompt, String userPrompt, boolean jsonMode) {
        return switch (role) {
            case "Orchestrator" -> splitClauses(userPrompt);
            case "Analyst" -> analyzeClause(userPrompt);
            case "Critic" -> auditAnalysis(userPrompt);
            case "Synthesizer" -> synthesizeReport(userPrompt);
            default -> throw new IllegalArgumentException("Unsupported role for rule-based fallback: " + role);
        };
    }

    private static String splitClauses(String userPrompt) {
        String marker = "Document text:\n";
        int idx = userPrompt.indexOf(marker);
        String doc = idx >= 0 ? userPrompt.substring(idx + marker.length()).trim() : userPrompt.trim();

        String[] rawBlocks = doc.split("(?m)\\n\\s*\\n+");
        List<Map<String, Object>> clauses = new ArrayList<>();

        for (String rawBlock : rawBlocks) {
            String block = rawBlock.trim();
            if (block.isEmpty()) {
                continue;
            }
            // Skip lone title header lines such as "INTERNSHIP OFFER LETTER (SAMPLE ...)"
            if (block.equals(block.toUpperCase(Locale.ROOT)) && block.length() < 90 && !block.contains(".")) {
                continue;
            }
            if (clauses.size() >= 8) {
                break;
            }

            String heading = deriveHeading(block, clauses.size() + 1);
            String excerpt = block;
            if (clauses.size() == 0 && rawBlocks.length == 1 && block.length() > 300) {
                // Single dense paragraph without blank lines: split on numbered markers
                List<String> split = splitInlineNumbered(block);
                if (split.size() > 1) {
                    for (String piece : split) {
                        if (clauses.size() >= 8) {
                            break;
                        }
                        String trimmed = piece.trim();
                        if (!trimmed.isEmpty()) {
                            Map<String, Object> c = Json.object();
                            c.put("heading", deriveHeading(trimmed, clauses.size() + 1));
                            c.put("excerpt", trimmed);
                            clauses.add(c);
                        }
                    }
                    break;
                }
            }

            Map<String, Object> c = Json.object();
            c.put("heading", heading);
            c.put("excerpt", excerpt);
            clauses.add(c);
        }

        if (clauses.isEmpty()) {
            Map<String, Object> fallback = Json.object();
            fallback.put("heading", "Document Clause 1");
            fallback.put("excerpt", doc.isEmpty() ? "(empty)" : doc);
            clauses.add(fallback);
        }

        Map<String, Object> root = Json.object();
        root.put("clauses", clauses);
        return Json.stringifyCompact(root);
    }

    private static List<String> splitInlineNumbered(String text) {
        String[] parts = text.split("(?=\\b\\d+[.)]\\s+[A-Z])");
        List<String> out = new ArrayList<>();
        for (String p : parts) {
            if (!p.trim().isEmpty()) {
                out.add(p.trim());
            }
        }
        return out;
    }

    private static String deriveHeading(String block, int index) {
        Matcher num = NUMBERED_HEADING.matcher(block);
        if (num.find()) {
            String firstLine = num.group(1).trim();
            int colon = firstLine.indexOf(':');
            String label = colon > 0 ? firstLine.substring(0, colon).trim() : firstLine;
            return clampWords(label, 6);
        }
        int colon = block.indexOf(':');
        if (colon > 2 && colon < 52 && !block.substring(0, colon).contains("\n")) {
            return clampWords(block.substring(0, colon).trim(), 6);
        }
        String lower = block.toLowerCase(Locale.ROOT);
        if (EXIT_PENALTY.matcher(lower).find()) return "Exit Penalty / Bond";
        if (NON_COMPETE.matcher(lower).find()) return "Non-Compete Restriction";
        if (IP_GRAB.matcher(lower).find()) return "IP & Personal Projects";
        if (UNPAID_TERMINATION.matcher(lower).find()) return "Termination & Pay";
        if (DELAYED_STIPEND.matcher(lower).find()) return "Stipend Payment Terms";
        if (LONG_HOURS.matcher(lower).find()) return "Working Hours & Overtime";
        return "Clause " + index;
    }

    private static String clampWords(String text, int maxWords) {
        String clean = text.replaceAll("^#+\\s*", "").replaceAll("\\s+", " ").trim();
        String[] words = clean.split(" ");
        if (words.length <= maxWords) {
            return clean;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < maxWords; i++) {
            if (i > 0) sb.append(' ');
            sb.append(words[i]);
        }
        return sb.toString();
    }

    private static String analyzeClause(String userPrompt) {
        String excerpt = extractGroup(EXCERPT_LINE, userPrompt, userPrompt);
        String heading = extractGroup(CLAUSE_HEADING_LINE, userPrompt, "Clause");
        String lower = (heading + "\n" + excerpt).toLowerCase(Locale.ROOT);

        List<String> matchedRisks = new ArrayList<>();
        List<String> explanations = new ArrayList<>();
        List<String> impacts = new ArrayList<>();
        List<String> indiaNotes = new ArrayList<>();
        List<String> questions = new ArrayList<>();
        List<String> verify = new ArrayList<>();

        boolean risky = false;
        boolean check = false;

        if (EXIT_PENALTY.matcher(lower).find()) {
            risky = true;
            matchedRisks.add("exit penalty");
            explanations.add("This clause asks you to pay a penalty or bond if you leave early, even for exams or health reasons.");
            impacts.add("An exit fee can lock you into an unhealthy internship or cost more than the stipend you earn.");
            indiaNotes.add("In India, blanket penalties and training bonds are often scrutinized for proportionality and actual loss incurred — verify exact rules before agreeing.");
            questions.add("Can you remove the exit penalty or add exceptions for college exams and medical emergencies?");
            questions.add("What exact training cost justifies this amount, and can a 1-2 week notice period replace it?");
            verify.add("Enforceability of internship exit penalties and liquidated damages under Indian contract law");
        }
        if (NON_COMPETE.matcher(lower).find()) {
            risky = true;
            matchedRisks.add("non-compete");
            explanations.add("This clause tries to block you from joining, interning with, or freelancing for other companies after leaving.");
            impacts.add("A broad post-internship ban can hurt placements, future internships, and campus hiring opportunities.");
            indiaNotes.add("Post-employment non-compete restrictions face strict scrutiny under Indian restraint-of-trade principles (commonly discussed under Section 27 concepts).");
            questions.add("Will you remove the post-internship non-compete entirely and rely on a narrower confidentiality clause instead?");
            verify.add("Validity of post-internship non-compete clauses under Section 27 of the Indian Contract Act");
        }
        if (IP_GRAB.matcher(lower).find()) {
            risky = true;
            matchedRisks.add("IP ownership");
            explanations.add("This clause claims company ownership over work you build outside internship hours, including personal, college, or hackathon projects.");
            impacts.add("You could lose rights to your own portfolio, final-year project, open-source repos, or hackathon submissions.");
            indiaNotes.add("Clarify written boundaries between work created for the company and independent student projects created on personal devices.");
            questions.add("Can you limit IP ownership strictly to work created for the company during internship hours using company resources?");
            questions.add("Will you add an explicit carve-out protecting my college coursework, personal projects, and hackathon submissions?");
            verify.add("Default IP ownership rules for interns vs employees under Indian copyright law");
        }
        if (UNPAID_TERMINATION.matcher(lower).find()) {
            risky = true;
            matchedRisks.add("termination without pay");
            explanations.add("This clause lets the company end the internship immediately without notice and withhold pay for work you already finished.");
            impacts.add("You carry all the financial risk with zero guarantee of receiving earned stipend for completed days.");
            indiaNotes.add("Withholding earned pay for completed work raises fairness and wage-protection concerns — confirm written payment obligations for days worked.");
            questions.add("Can you add a mutual notice period and guarantee pro-rata payment for every day worked prior to termination?");
            verify.add("Student intern protections against withholding earned stipend upon termination in India");
        }
        if (DELAYED_STIPEND.matcher(lower).find()) {
            check = true;
            matchedRisks.add("delayed stipend");
            explanations.add("This clause contains payment timing that looks delayed, conditional, vague, or unpaid.");
            impacts.add("Late or discretionary payouts make budgeting difficult and weaken accountability if the company stalls payment.");
            indiaNotes.add("Request a clear fixed monthly payout date (for example, by the 5th-7th of the following month) and written payment mode.");
            questions.add("What is the exact calendar date each month when the stipend will be transferred, and is it unconditional?");
            verify.add("Standard stipend payout timelines and enforceability of internship offer letters in India");
        }
        if (LONG_HOURS.matcher(lower).find()) {
            boolean extreme = lower.contains("no extra pay")
                || lower.contains("unpaid overtime")
                || lower.contains("7 days")
                || lower.contains("seven days")
                || lower.contains("12 hours")
                || lower.contains("14 hours")
                || lower.contains("mandatory weekend");
            if (extreme) {
                risky = true;
            } else {
                check = true;
            }
            matchedRisks.add("long hours");
            explanations.add("This clause signals extended hours, weekend/on-call work, or unpaid overtime expectations.");
            impacts.add("Unbounded hours can clash directly with classes, labs, and semester exams.");
            indiaNotes.add("Ask for clear daily/weekly caps and written exam-leave flexibility.");
            questions.add("What are the standard daily and weekly hours, and are overtime or weekend shifts optional or compensated?");
            verify.add("Working-hour expectations and overtime protections applicable to interns in India");
        }

        String rating;
        String plain;
        String why;
        String india;
        String confidence;

        if (!matchedRisks.isEmpty()) {
            rating = risky ? "RISKY" : "CHECK";
            plain = String.join(" ", explanations);
            why = String.join(" ", impacts);
            india = String.join(" ", indiaNotes);
            confidence = "medium";
        } else if (POSITIVE_FAIR.matcher(lower).find()) {
            rating = "SAFE";
            plain = "This clause describes clear, student-friendly terms (such as stated stipend schedule, mentorship, or a completion certificate) with no risky traps detected by local rules.";
            why = "Clear expectations around pay, mentorship, and certificates help protect your time and confirm what you receive.";
            india = "Looks standard under offline rule checks. Still confirm exact dates, bank-transfer details, and certificate criteria in writing.";
            confidence = "medium";
        } else {
            rating = "CHECK";
            plain = "Offline rule-based mode did not spot a major red-flag keyword here, so double-check the exact wording, dates, amounts, and conditions manually.";
            why = "Subtle obligations or missing numbers can still create confusion even without classic trap phrases.";
            india = "General educational check only — run with Gemini or verify in Irys for deeper legal nuance.";
            questions.add("Could you clarify any exact numbers, deadlines, or exceptions missing from this clause in writing?");
            verify.add("Review clause \"" + heading + "\" for jurisdiction-specific context in Irys");
            confidence = "low";
        }

        Map<String, Object> out = Json.object();
        out.put("rating", rating);
        out.put("plainExplanation", plain);
        out.put("whyItMatters", why);
        out.put("indiaContext", india);
        out.put("questionsToAsk", questions);
        out.put("verifyWithIrys", verify);
        out.put("confidence", confidence);
        return Json.stringifyCompact(out);
    }

    private static String auditAnalysis(String userPrompt) {
        String excerpt = extractGroup(EXCERPT_LINE, userPrompt, "");
        String rating = extractGroup(ANALYST_RATING_LINE, userPrompt, "CHECK");
        String lower = excerpt.toLowerCase(Locale.ROOT);

        List<String> issues = new ArrayList<>();
        List<String> followUps = new ArrayList<>();

        boolean hasHardRisk = EXIT_PENALTY.matcher(lower).find()
            || NON_COMPETE.matcher(lower).find()
            || IP_GRAB.matcher(lower).find()
            || UNPAID_TERMINATION.matcher(lower).find();

        if ("SAFE".equals(rating) && hasHardRisk) {
            issues.add("Clause excerpt matches a high-risk pattern (penalty, non-compete, IP grab, or unpaid termination) but was rated SAFE.");
            followUps.add("Re-classify this clause as RISKY and add negotiation questions.");
        }

        Map<String, Object> out = Json.object();
        if (issues.isEmpty()) {
            out.put("verdict", "PASS");
            out.put("flaggedIssues", List.of());
            out.put("followUpQuestions", List.of());
            out.put("rationale", "Offline rule-based audit confirmed the rating aligns with keyword risk checks.");
        } else {
            out.put("verdict", "NEEDS_REVISION");
            out.put("flaggedIssues", issues);
            out.put("followUpQuestions", followUps);
            out.put("rationale", "High-risk term detected that must not be marked SAFE.");
        }
        return Json.stringifyCompact(out);
    }

    private static String synthesizeReport(String userPrompt) {
        String title = extractLineValue(userPrompt, "Document Title:", "Student Document");
        String countsLine = extractLineValue(userPrompt, "Counts:", "SAFE=0, CHECK=0, RISKY=0");

        StringBuilder sb = new StringBuilder();
        sb.append("# ClauseClear Report: ").append(title).append("\n\n");
        sb.append("> **Mode:** Offline rule-based mode — analyzed locally using keyword and pattern rules ")
            .append("(exit penalties, non-competes, IP ownership, termination without pay, delayed stipends, and long hours).\n\n");

        sb.append("## Traffic-Light Summary\n\n");
        sb.append("**").append(countsLine.replace("=", ": ").replace(", ", " · ")).append("**\n\n");
        sb.append("Review every `RISKY` clause carefully before signing, clarify `CHECK` items in writing, ")
            .append("and verify India-specific legal points in **Irys** or with a qualified lawyer.\n\n");

        sb.append("## Clause-by-Clause Breakdown\n\n");
        String[] sections = userPrompt.split("(?m)(?=^### Clause \\d+:)");
        Set<String> allQuestions = new LinkedHashSet<>();
        Set<String> allVerify = new LinkedHashSet<>();

        for (String sec : sections) {
            if (!sec.startsWith("### Clause ")) {
                continue;
            }
            String[] lines = sec.split("\\r?\\n");
            String heading = lines[0];
            String excerpt = extractLineValue(sec, "Excerpt:", "");
            String rating = extractLineValue(sec, "Rating:", "CHECK");
            String plain = extractLineValue(sec, "Plain explanation:", "");
            String why = extractLineValue(sec, "Why it matters:", "");
            String india = extractLineValue(sec, "India context:", "");

            sb.append(heading).append("\n");
            sb.append("- **Rating:** `").append(rating).append("`\n");
            if (!excerpt.isEmpty()) sb.append("- **Original wording:** ").append(excerpt).append("\n");
            if (!plain.isEmpty()) sb.append("- **In plain words:** ").append(plain).append("\n");
            if (!why.isEmpty()) sb.append("- **Why it matters:** ").append(why).append("\n");
            if (!india.isEmpty()) sb.append("- **India context:** ").append(india).append("\n");

            List<String> qs = extractBulletBlock(sec, "Questions to ask:");
            if (!qs.isEmpty()) {
                sb.append("- **Questions to ask:**\n");
                for (String q : qs) {
                    sb.append("  - ").append(q).append("\n");
                    allQuestions.add(q);
                }
            }
            List<String> vs = extractBulletBlock(sec, "Verify with Irys:");
            allVerify.addAll(vs);
            sb.append("\n");
        }

        sb.append("## Top Questions to Ask Before Signing\n\n");
        if (allQuestions.isEmpty()) {
            sb.append("- Confirm all payment dates, working hours, and certificate criteria in writing before signing.\n");
        } else {
            for (String q : allQuestions) {
                sb.append("- ").append(q).append("\n");
            }
        }
        sb.append("\n");

        sb.append("## Unresolved Critic Caveats & Verify With Irys\n\n");
        sb.append("Because this report ran in **Offline rule-based mode**, subtle context and case-law nuances were not evaluated by Gemini. ");
        sb.append("Verify the exact statutory and legal points below in **Irys** before relying on them.\n");
        if (!allVerify.isEmpty()) {
            sb.append("\n");
            for (String v : allVerify) {
                sb.append("- ").append(v).append("\n");
            }
        }
        return sb.toString().trim();
    }

    private static String extractGroup(Pattern pattern, String text, String fallback) {
        Matcher m = pattern.matcher(text);
        return m.find() ? m.group(1).trim() : fallback;
    }

    private static String extractLineValue(String text, String prefix, String fallback) {
        for (String line : text.split("\\r?\\n")) {
            if (line.startsWith(prefix)) {
                return line.substring(prefix.length()).trim();
            }
        }
        return fallback;
    }

    private static List<String> extractBulletBlock(String text, String header) {
        List<String> items = new ArrayList<>();
        String[] lines = text.split("\\r?\\n");
        boolean inBlock = false;
        for (String line : lines) {
            if (line.startsWith(header)) {
                inBlock = true;
                continue;
            }
            if (inBlock) {
                if (line.startsWith("- ")) {
                    items.add(line.substring(2).trim());
                } else {
                    break;
                }
            }
        }
        return items;
    }

    public static Map<String, String> ruleCoverageSummary() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("exit_penalty", "RISKY");
        m.put("non_compete", "RISKY");
        m.put("ip_ownership", "RISKY");
        m.put("termination_without_pay", "RISKY");
        m.put("delayed_stipend", "CHECK");
        m.put("long_hours", "CHECK / RISKY");
        return m;
    }
}
