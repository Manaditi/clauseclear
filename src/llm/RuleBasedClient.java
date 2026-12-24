package llm;

import state.Json;

import java.util.ArrayList;
import java.util.EnumMap;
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
 * Every risk explanation, impact note, India context, and question list is keyed directly to its RuleId.
 */
public final class RuleBasedClient implements LlmClient {

    public static final String MODEL_NAME = "offline-rule-based";

    public enum RuleId {
        EXIT_PENALTY,
        NON_COMPETE,
        IP_OWNERSHIP,
        TERMINATION_WITHOUT_PAY,
        DELAYED_STIPEND,
        LONG_HOURS
    }

    private record Rule(
        RuleId id,
        String label,
        String defaultHeading,
        Pattern pattern,
        boolean alwaysRisky,
        String plainExplanation,
        String whyItMatters,
        String indiaContext,
        List<String> questionsToAsk,
        List<String> verifyWithIrys
    ) {}

    private static final Pattern NUMBERED_HEADING = Pattern.compile("(?m)^\\s*\\d+[.)]\\s+(.+)$");
    private static final Pattern EXCERPT_LINE = Pattern.compile("(?s)Verbatim excerpt:\\s*\"(.*)\"\\s*\\nRound:");
    private static final Pattern CLAUSE_HEADING_LINE = Pattern.compile("(?m)^Clause\\s+\\d+:\\s+(.+)$");
    private static final Pattern ANALYST_RATING_LINE = Pattern.compile("(?m)^Analyst rating:\\s+(SAFE|CHECK|RISKY)");

    private static final Pattern POSITIVE_STIPEND = Pattern.compile(
        "monthly stipend|bank transfer|by the \\d+(?:st|nd|rd|th)"
    );
    private static final Pattern POSITIVE_MENTORSHIP = Pattern.compile(
        "mentor(?:ship)?|completion certificate|weekly[ -]+(?:learning[ -]+)?check-?in"
    );

    private static final Map<RuleId, Rule> RULES = buildRules();

    private static Map<RuleId, Rule> buildRules() {
        Map<RuleId, Rule> map = new EnumMap<>(RuleId.class);

        map.put(RuleId.EXIT_PENALTY, new Rule(
            RuleId.EXIT_PENALTY,
            "exit penalty",
            "Exit Penalty / Bond",
            Pattern.compile(
                "exit penalty|training bond|liquidated damages|training compensation|penalty[^.\\n]{0,30}leav|\\bbond\\b|leaves?[ \\t]+(?:early|for any reason|before completing)|pay[ \\t]+(?:rs\\.?|inr|\\u20b9)[ \\t]*[\\d,]+"
            ),
            true,
            "This clause asks you to pay an exit penalty or training bond if you leave early, even for exams or health reasons.",
            "An exit fee can lock you into an unhealthy internship or cost more than the stipend you earn.",
            "In India, blanket penalties and training bonds are often scrutinized for proportionality and actual loss incurred - verify exact rules before agreeing.",
            List.of(
                "Can you remove the exit penalty or add exceptions for college exams and medical emergencies?",
                "What exact training cost justifies this amount, and can a 1-2 week notice period replace it?"
            ),
            List.of("Enforceability of internship exit penalties and liquidated damages under Indian contract law")
        ));

        map.put(RuleId.NON_COMPETE, new Rule(
            RuleId.NON_COMPETE,
            "non-compete",
            "Non-Compete Restriction",
            Pattern.compile(
                "non-?compete|shall not join|cannot join|not work for|freelance for|competitor|restraint of trade|exclusivity clause|work exclusively for"
            ),
            true,
            "This non-compete clause tries to block you from joining, interning with, or freelancing for other companies after leaving.",
            "A broad post-internship non-compete ban can hurt placements, future internships, and campus hiring opportunities.",
            "Post-employment non-compete restrictions face strict scrutiny under Indian restraint-of-trade principles (commonly discussed under Section 27 concepts).",
            List.of("Will you remove the post-internship non-compete entirely and rely on a narrower confidentiality clause instead?"),
            List.of("Validity of post-internship non-compete clauses under Section 27 of the Indian Contract Act")
        ));

        map.put(RuleId.IP_OWNERSHIP, new Rule(
            RuleId.IP_OWNERSHIP,
            "IP ownership",
            "IP & Personal Projects",
            Pattern.compile(
                "personal projects?|personal laptops?|hackathons?|college projects?|outside working hours|intellectual property|\\bip ownership\\b|all code|all rights[^.\\n]{0,30}assign|weekends?[^.\\n]{0,40}belong|belong exclusively|ownership of personal"
            ),
            true,
            "This clause claims company IP ownership over work you build outside internship hours, including personal projects, college coursework, or hackathon submissions.",
            "You could lose rights to your own portfolio, final-year college project, open-source repos, or hackathon work.",
            "Clarify written boundaries between work created for the company and independent student projects created on personal laptops.",
            List.of(
                "Can you limit IP ownership strictly to work created for the company during internship hours using company resources?",
                "Will you add an explicit carve-out protecting my personal projects, college coursework, and hackathon submissions?"
            ),
            List.of("Default IP ownership rules for interns vs employees under Indian copyright law")
        ));

        map.put(RuleId.TERMINATION_WITHOUT_PAY, new Rule(
            RuleId.TERMINATION_WITHOUT_PAY,
            "termination without pay",
            "Termination & Pay",
            Pattern.compile(
                "terminate[^.\\n]{0,60}without notice|unilateral termination|without giving any reason|withhold[^.\\n]{0,40}(?:unpaid[ \\t]+)?stipend|unpaid stipend|without pay|forfeit[^.\\n]{0,30}stipend|termination without|no notice period"
            ),
            true,
            "This clause lets the company end the internship (termination) immediately without notice and withhold pay or stipend for work you already finished.",
            "You carry all the financial risk with zero guarantee of receiving earned pay for completed days.",
            "Withholding earned pay for completed work raises fairness and wage-protection concerns in India - confirm written payment obligations for days worked.",
            List.of("Can you add a mutual notice period and guarantee pro-rata pay for every day worked prior to termination?"),
            List.of("Student intern protections against withholding earned stipend upon termination in India")
        ));

        map.put(RuleId.DELAYED_STIPEND, new Rule(
            RuleId.DELAYED_STIPEND,
            "delayed stipend",
            "Stipend Payment Terms",
            Pattern.compile(
                "delay(?:ed)?[ \\t]*(?:stipend|payment)|within[ \\t]+(?:45|60|90)[ \\t]+days|after[ \\t]+(?:45|60|90)[ \\t]+days|upon completion[^.\\n]{0,25}paid|discretion[^.\\n]{0,25}stipend|subject to approval[^.\\n]{0,25}payment|unpaid[ \\t]+internship|no stipend|without stipend|deferred payment"
            ),
            false,
            "This clause contains delayed stipend or payment timing that looks conditional, vague, or unpaid.",
            "Late or discretionary payouts make budgeting difficult and weaken accountability if payment stalls.",
            "In India, ask for a clear fixed monthly payout date (for example, by the 5th-7th of the following month) and written bank-transfer details.",
            List.of("What is the exact calendar date each month when the stipend will be transferred, and is it unconditional?"),
            List.of("Standard stipend payout timelines and enforceability of internship offer letters in India")
        ));

        map.put(RuleId.LONG_HOURS, new Rule(
            RuleId.LONG_HOURS,
            "long hours",
            "Working Hours & Overtime",
            Pattern.compile(
                "overtime|beyond[ \\t]+\\d+[ \\t]+hours|(?:10|11|12|14)[ \\t]+hours|six[ \\t]+days|6[ \\t]+days|7[ \\t]+days|seven[ \\t]+days|sundays?|late[- ]night|on-?call|no extra pay|unpaid overtime|mandatory[ \\t]+weekend|extended hours"
            ),
            false,
            "This clause signals long working hours, weekend or on-call shifts, or unpaid overtime expectations.",
            "Unbounded hours can clash directly with classes, labs, and semester exams.",
            "Ask for clear daily and weekly hour caps and written exam-leave flexibility under your internship terms in India.",
            List.of("What are the standard daily and weekly hours, and are overtime or weekend shifts optional or compensated?"),
            List.of("Working-hour expectations and overtime protections applicable to interns in India")
        ));

        return map;
    }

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
            if (block.equals(block.toUpperCase(Locale.ROOT)) && block.length() < 90 && !block.contains(".")) {
                continue;
            }
            if (clauses.size() >= 8) {
                break;
            }
            if (clauses.isEmpty() && rawBlocks.length == 1 && block.length() > 300) {
                List<String> split = splitInlineNumbered(block);
                if (split.size() > 1) {
                    for (String piece : split) {
                        if (clauses.size() >= 8) break;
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
            c.put("heading", deriveHeading(block, clauses.size() + 1));
            c.put("excerpt", block);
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
        for (Rule rule : RULES.values()) {
            if (rule.pattern().matcher(lower).find()) {
                return rule.defaultHeading();
            }
        }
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
        // Match strictly against the clause excerpt itself so heading/body boundaries can never cross-match.
        String lowerExcerpt = excerpt.toLowerCase(Locale.ROOT);

        List<Rule> matched = matchRules(lowerExcerpt);

        String rating;
        String plain;
        String why;
        String india;
        String confidence;
        List<String> questions = new ArrayList<>();
        List<String> verify = new ArrayList<>();

        if (!matched.isEmpty()) {
            boolean risky = false;
            List<String> plains = new ArrayList<>();
            List<String> whys = new ArrayList<>();
            List<String> indias = new ArrayList<>();
            Set<String> uniqueQuestions = new LinkedHashSet<>();
            Set<String> uniqueVerify = new LinkedHashSet<>();

            for (Rule rule : matched) {
                if (rule.alwaysRisky()) {
                    risky = true;
                } else if (rule.id() == RuleId.LONG_HOURS && isExtremeHours(lowerExcerpt)) {
                    risky = true;
                }
                plains.add(rule.plainExplanation());
                whys.add(rule.whyItMatters());
                indias.add(rule.indiaContext());
                uniqueQuestions.addAll(rule.questionsToAsk());
                uniqueVerify.addAll(rule.verifyWithIrys());
            }

            rating = risky ? "RISKY" : "CHECK";
            plain = String.join(" ", plains);
            why = String.join(" ", whys);
            india = String.join(" ", indias);
            questions.addAll(uniqueQuestions);
            verify.addAll(uniqueVerify);
            confidence = "medium";
        } else if (POSITIVE_STIPEND.matcher(lowerExcerpt).find()) {
            rating = "SAFE";
            plain = "This clause states a clear monthly stipend amount, duration, and fixed bank-transfer payment schedule with no risky traps detected.";
            why = "Knowing how much and when you get paid protects your time and lets you budget reliably.";
            india = "Looks standard under offline rule checks. Keep written confirmation of the stipend amount, payment date, and bank-transfer mode.";
            confidence = "medium";
        } else if (POSITIVE_MENTORSHIP.matcher(lowerExcerpt).find()) {
            rating = "SAFE";
            plain = "This clause commits to mentorship, regular check-ins, and a completion certificate after finishing the internship.";
            why = "Structured mentorship and a completion certificate give you learning support and verifiable proof of experience for placements.";
            india = "Looks standard under offline rule checks. Confirm the certificate format and criteria for receiving it in writing.";
            confidence = "medium";
        } else {
            rating = "CHECK";
            plain = "Offline rule-based mode did not spot a known risk pattern here, so review the exact wording, dates, amounts, and conditions manually.";
            why = "Subtle obligations or missing numbers can still create confusion even without classic trap phrases.";
            india = "General educational check only - run with Gemini or verify in Irys for deeper legal nuance.";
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

    private static List<Rule> matchRules(String lowerExcerpt) {
        List<Rule> matched = new ArrayList<>();
        for (Rule rule : RULES.values()) {
            if (rule.pattern().matcher(lowerExcerpt).find()) {
                matched.add(rule);
            }
        }
        return matched;
    }

    private static boolean isExtremeHours(String lower) {
        return lower.contains("no extra pay")
            || lower.contains("unpaid overtime")
            || lower.contains("7 days")
            || lower.contains("seven days")
            || lower.contains("12 hours")
            || lower.contains("14 hours")
            || lower.contains("mandatory weekend");
    }

    private static String auditAnalysis(String userPrompt) {
        String excerpt = extractGroup(EXCERPT_LINE, userPrompt, "");
        String rating = extractGroup(ANALYST_RATING_LINE, userPrompt, "CHECK");
        List<Rule> matched = matchRules(excerpt.toLowerCase(Locale.ROOT));

        List<String> issues = new ArrayList<>();
        List<String> followUps = new ArrayList<>();
        for (Rule rule : matched) {
            if ("SAFE".equals(rating) && rule.alwaysRisky()) {
                issues.add("Clause matches high-risk rule (" + rule.label() + ") but was rated SAFE.");
                followUps.add("Re-classify this clause as RISKY and include its negotiation questions.");
            }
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
        sb.append("> **Mode:** Offline rule-based mode - analyzed locally using keyword and pattern rules ")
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
            if (!sec.startsWith("### Clause ")) continue;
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
            allVerify.addAll(extractBulletBlock(sec, "Verify with Irys:"));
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
        for (Rule rule : RULES.values()) {
            m.put(rule.id().name().toLowerCase(Locale.ROOT), rule.alwaysRisky() ? "RISKY" : "CHECK / RISKY");
        }
        return m;
    }
}
