package com.sovereignvoice.granna.match

/**
 * Bidirectional English nickname table.
 *
 * Granna will say "Betty" for a contact filed as "Elizabeth Hargrove", or
 * "Peggy" for "Margaret". No amount of phonetic cleverness bridges that gap —
 * the two names genuinely do not sound alike. It needs a lookup.
 *
 * The table is deliberately generous: a false expansion costs us a slightly
 * noisier candidate list, while a missing one costs her the call.
 */
object Nicknames {

    /** formal name -> the short forms people actually use */
    private val FORMAL_TO_SHORT: Map<String, List<String>> = mapOf(
        "abigail" to listOf("abby", "abbie", "gail"),
        "adelaide" to listOf("addie", "della"),
        "albert" to listOf("al", "bert", "bertie"),
        "alexander" to listOf("alex", "alec", "sandy", "xander"),
        "alexandra" to listOf("alex", "sandra", "sandy", "lexi"),
        "alfred" to listOf("alf", "alfie", "fred"),
        "alice" to listOf("allie", "elsie"),
        "amanda" to listOf("mandy", "manda"),
        "andrew" to listOf("andy", "drew"),
        "ann" to listOf("annie", "nan", "nancy"),
        "anne" to listOf("annie", "nan", "nancy"),
        "anthony" to listOf("tony", "ant"),
        "antoinette" to listOf("toni", "netta"),
        "arthur" to listOf("art", "artie"),
        "barbara" to listOf("barb", "barbie", "babs"),
        "beatrice" to listOf("bea", "beatty", "trixie"),
        "benjamin" to listOf("ben", "benny", "benji"),
        "bernard" to listOf("bernie", "barney"),
        "bradley" to listOf("brad"),
        "brian" to listOf("bri"),
        "bridget" to listOf("bridie", "biddy"),
        "carolyn" to listOf("carol", "lynn"),
        "caroline" to listOf("carol", "carrie", "callie", "lina"),
        "catherine" to listOf("cathy", "kate", "katie", "kitty", "cate", "kay"),
        "katherine" to listOf("kathy", "kate", "katie", "kitty", "kay"),
        "kathleen" to listOf("kathy", "kate", "kitty"),
        "cecilia" to listOf("cissy", "celia"),
        "charles" to listOf("charlie", "chuck", "chas", "chip"),
        "charlotte" to listOf("lottie", "charlie", "carly"),
        "christina" to listOf("chris", "tina", "christy"),
        "christine" to listOf("chris", "chrissy", "tina"),
        "christopher" to listOf("chris", "kit", "topher"),
        "clarence" to listOf("clare"),
        "clifford" to listOf("cliff"),
        "constance" to listOf("connie"),
        "cynthia" to listOf("cindy", "cyn"),
        "daniel" to listOf("dan", "danny"),
        "danielle" to listOf("dani", "danny"),
        "david" to listOf("dave", "davey"),
        "deborah" to listOf("deb", "debbie", "debby"),
        "dennis" to listOf("denny"),
        "dolores" to listOf("lola", "dodie"),
        "donald" to listOf("don", "donnie"),
        "dorothy" to listOf("dot", "dottie", "dolly", "dora"),
        "douglas" to listOf("doug"),
        "edward" to listOf("ed", "eddie", "ted", "teddy", "ned"),
        "edwin" to listOf("ed", "eddie"),
        "eleanor" to listOf("ellie", "nell", "nellie", "nora"),
        "elizabeth" to listOf("liz", "lizzie", "beth", "betty", "betsy", "eliza", "libby", "bess"),
        "ellen" to listOf("nellie", "elle"),
        "emily" to listOf("em", "emmy"),
        "eugene" to listOf("gene"),
        "florence" to listOf("flo", "flossie"),
        "frances" to listOf("fran", "franny", "frankie"),
        "francis" to listOf("frank", "frankie"),
        "franklin" to listOf("frank", "frankie"),
        "frederick" to listOf("fred", "freddie", "fritz"),
        "genevieve" to listOf("genny", "eve"),
        "geoffrey" to listOf("geoff", "jeff"),
        "george" to listOf("georgie"),
        "gerald" to listOf("jerry", "gerry"),
        "geraldine" to listOf("gerry", "jerry", "dina"),
        "gertrude" to listOf("gertie", "trudy"),
        "gregory" to listOf("greg"),
        "harold" to listOf("harry", "hal"),
        "harriet" to listOf("hattie", "hetty"),
        "helen" to listOf("nell", "nellie", "lena"),
        "henry" to listOf("hank", "harry", "hal"),
        "herbert" to listOf("herb", "bert"),
        "howard" to listOf("howie"),
        "irene" to listOf("rene", "renie"),
        "isabel" to listOf("izzy", "bella", "belle"),
        "isabella" to listOf("izzy", "bella", "belle"),
        "jacob" to listOf("jake", "jack"),
        "james" to listOf("jim", "jimmy", "jamie", "jem"),
        "janet" to listOf("jan", "jannie"),
        "jasper" to listOf("jap"),
        "jeffrey" to listOf("jeff"),
        "jennifer" to listOf("jen", "jenny"),
        "jeremy" to listOf("jerry"),
        "jerome" to listOf("jerry"),
        "joan" to listOf("joanie"),
        "joanna" to listOf("jo", "joanie"),
        "johanna" to listOf("hannah", "jo"),
        "john" to listOf("johnny", "jack", "jock"),
        "jonathan" to listOf("jon", "jonny", "nathan"),
        "joseph" to listOf("joe", "joey", "jos"),
        "josephine" to listOf("jo", "josie", "fina"),
        "joshua" to listOf("josh"),
        "judith" to listOf("judy", "jude"),
        "julia" to listOf("julie", "jules"),
        "kenneth" to listOf("ken", "kenny"),
        "lawrence" to listOf("larry", "laurie"),
        "leonard" to listOf("leo", "len", "lenny"),
        "leslie" to listOf("les"),
        "lillian" to listOf("lil", "lily", "lilly"),
        "linda" to listOf("lindy"),
        "lorraine" to listOf("lori", "raine"),
        "louis" to listOf("lou", "louie"),
        "louise" to listOf("lou", "lulu"),
        "lucille" to listOf("lucy", "lu"),
        "margaret" to listOf("maggie", "meg", "peggy", "peg", "marge", "margie", "greta", "daisy", "midge"),
        "marjorie" to listOf("marge", "margie", "midge"),
        "marion" to listOf("mari"),
        "martha" to listOf("marty", "mattie", "patty"),
        "martin" to listOf("marty"),
        "mary" to listOf("molly", "mamie", "mae", "polly"),
        "matthew" to listOf("matt", "matty"),
        "maureen" to listOf("mo", "reeny"),
        "maurice" to listOf("morrie", "moe"),
        "melissa" to listOf("mel", "missy", "lissa"),
        "michael" to listOf("mike", "mick", "mickey", "mikey"),
        "michelle" to listOf("shelly", "mich"),
        "mildred" to listOf("millie", "milly"),
        "nancy" to listOf("nan", "nannie"),
        "nathaniel" to listOf("nate", "nathan"),
        "nicholas" to listOf("nick", "nicky", "cole"),
        "norman" to listOf("norm"),
        "pamela" to listOf("pam", "pammy"),
        "patricia" to listOf("pat", "patty", "patsy", "tricia", "trish"),
        "patrick" to listOf("pat", "paddy", "rick"),
        "paula" to listOf("paulie"),
        "penelope" to listOf("penny"),
        "peter" to listOf("pete", "petey"),
        "philip" to listOf("phil", "pip"),
        "phillip" to listOf("phil", "pip"),
        "phyllis" to listOf("phyl"),
        "priscilla" to listOf("prissy", "cilla"),
        "rachel" to listOf("rae", "shelly"),
        "ralph" to listOf("ralphie"),
        "raymond" to listOf("ray"),
        "rebecca" to listOf("becky", "becca", "beck"),
        "reginald" to listOf("reggie", "reg"),
        "richard" to listOf("rick", "ricky", "dick", "rich", "richie"),
        "robert" to listOf("bob", "bobby", "rob", "robbie", "bert"),
        "roberta" to listOf("bobbie", "robbie", "berta"),
        "rodney" to listOf("rod"),
        "roger" to listOf("rodge"),
        "ronald" to listOf("ron", "ronnie"),
        "rosalind" to listOf("roz", "rosie"),
        "rose" to listOf("rosie"),
        "rosemary" to listOf("rosie", "romy"),
        "russell" to listOf("russ", "rusty"),
        "ruth" to listOf("ruthie"),
        "samuel" to listOf("sam", "sammy"),
        "samantha" to listOf("sam", "sammy", "mantha"),
        "sandra" to listOf("sandy"),
        "sarah" to listOf("sally", "sadie"),
        "sara" to listOf("sally", "sadie"),
        "sharon" to listOf("shari", "sherry"),
        "sheila" to listOf("shelly"),
        "shirley" to listOf("shirl"),
        "stanley" to listOf("stan"),
        "stephanie" to listOf("steph", "stevie", "annie"),
        "stephen" to listOf("steve", "stevie"),
        "steven" to listOf("steve", "stevie"),
        "susan" to listOf("sue", "susie", "suzy"),
        "suzanne" to listOf("sue", "susie", "suzy"),
        "sylvia" to listOf("syl", "sylvie"),
        "terence" to listOf("terry"),
        "teresa" to listOf("terry", "tess", "tessa"),
        "theresa" to listOf("terry", "tess", "tessa", "tracy"),
        "theodore" to listOf("ted", "teddy", "theo"),
        "thomas" to listOf("tom", "tommy"),
        "timothy" to listOf("tim", "timmy"),
        "valerie" to listOf("val"),
        "veronica" to listOf("ronnie", "vera"),
        "victor" to listOf("vic"),
        "victoria" to listOf("vicky", "vickie", "tori"),
        "vincent" to listOf("vince", "vinny"),
        "virginia" to listOf("ginny", "ginger", "jinny"),
        "vivian" to listOf("viv"),
        "walter" to listOf("walt", "wally"),
        "wilhelmina" to listOf("mina", "billie", "willa"),
        "william" to listOf("will", "bill", "billy", "willie", "liam"),
        "winifred" to listOf("winnie", "freda"),
        "zachary" to listOf("zach", "zack")
    )

    /** short form -> every formal name it could stand for */
    private val SHORT_TO_FORMAL: Map<String, List<String>> = buildMap {
        for ((formal, shorts) in FORMAL_TO_SHORT) {
            for (short in shorts) {
                put(short, (get(short) ?: emptyList()) + formal)
            }
        }
    }

    /**
     * Family and relationship words. Granna is as likely to say "my daughter"
     * as a first name, and phones often store these as the contact name
     * outright.
     */
    val RELATIONSHIP_TERMS: Set<String> = setOf(
        "mom", "mother", "mum", "mama", "momma",
        "dad", "father", "papa", "pop", "pa",
        "son", "daughter", "sister", "brother", "sis", "bro",
        "grandson", "granddaughter", "grandma", "grandmother", "grandpa", "grandfather",
        "granna", "nana", "nan", "gran", "granny", "mamaw", "memaw", "papaw", "pepaw",
        "aunt", "auntie", "uncle", "cousin", "niece", "nephew",
        "husband", "wife", "neighbor", "neighbour", "doctor", "dr", "nurse", "pharmacy"
    )

    /** Every alternate form of [name] — its short forms and its formal forms. */
    fun variantsOf(name: String): Set<String> {
        val key = name.lowercase().trim()
        if (key.isEmpty()) return emptySet()
        val out = linkedSetOf(key)
        FORMAL_TO_SHORT[key]?.let { out.addAll(it) }
        SHORT_TO_FORMAL[key]?.let { formals ->
            out.addAll(formals)
            // A nickname's siblings are also plausible: "Betty" -> "Liz".
            for (f in formals) FORMAL_TO_SHORT[f]?.let { out.addAll(it) }
        }
        return out
    }

    /** True when the two names are known nickname forms of each other. */
    fun areRelated(a: String, b: String): Boolean {
        val x = a.lowercase().trim()
        val y = b.lowercase().trim()
        if (x == y) return true
        return variantsOf(x).contains(y) || variantsOf(y).contains(x)
    }
}
