package com.bobobei.capture

// 0..12 per suit: digits, skip, reverse, draw two. 52 = wild, 53 = draw four.
internal val suits = listOf("红 · 脉冲","蓝 · 潮汐","绿 · 呼吸","黄 · 混沌")
internal fun face(c:Int) = when(c) {
    52 -> "换色"
    53 -> "+4"
    else -> when(c%13) { 10 -> "禁止"; 11 -> "反转"; 12 -> "+2"; else -> (c%13).toString() }
}
internal fun title(c:Int) = if(c>=52) face(c) else suits[c/13].first().toString()+face(c)
internal fun legal(c:Int, top:Int, suit:Int, response:Boolean):Boolean {
    if(response) return (c<52 && c%13==11 && c/13==suit && top!=53) ||
        (top<52 && top%13==12 && c<52 && c%13==12)
    return c>=52 || c%13==0 || c/13==suit || (top<52 && c%13==top%13)
}
internal fun duration(c:Int) = when(c) {
    52 -> 0; 53 -> 10
    else -> when(c%13) { 0,11 -> 0; 10 -> 4; 12 -> 6; else -> c%13+1 }
}

internal class PulseGame {
    private val deck=mutableListOf<Int>().apply {
        repeat(4) { s ->
            add(s*13)
            repeat(2) { for(n in 1..12) add(s*13+n) }
            add(52); add(53)
        }
        shuffle()
    }
    val hands=List(2){ MutableList(7){ deck.removeAt(deck.lastIndex) } }
    var top=deck.removeAt(deck.indexOfFirst { it<52 && it%13 in 1..9 })
    private val used=mutableListOf<Int>()
    var suit=top/13
    var turn=(0..1).random()
    private val played=intArrayOf(-1,-1)
    private val stamp=IntArray(2)
    var rev=0
    var winner=-1
    var pending=-1
    var debt=0
    private var bluff=false
    private var drawn=-1
    private var exposed=-1
    private val called=BooleanArray(2)
    private var event=0
    private var target=-1
    private var effect=-1
    private var color=0
    private var note="首张为数字牌"
    private var deadline=now()+20000
    private fun now()=System.nanoTime()/1000000
    private fun draw(p:Int,n:Int) {
        repeat(n) {
            if(deck.isEmpty()) { deck.addAll(used); used.clear(); deck.shuffle() }
            if(deck.isEmpty()) { winner=2; note="无牌可摸，平局"; return }
            hands[p].add(deck.removeAt(deck.lastIndex))
        }
        called[p]=false
        if(exposed==p) exposed=-1
    }
    private fun next(p:Int) {
        turn=p; pending=-1; debt=0; drawn=-1
        deadline=now()+20000
        if(winner<0) winner=hands.indexOfFirst { it.isEmpty() }
    }
    private fun emit(p:Int,c:Int) { event++; target=p; effect=c; color=suit }
    private fun settle(reverse:Boolean=false, challenge:Boolean=false) {
        val card=pending
        val victim=if(reverse || (challenge && bluff)) 1-turn else turn
        val n=if(challenge && !bluff) 6 else debt
        if(n>0) draw(victim,n)
        emit(victim,card)
        note=(if(reverse) "反弹 " else if(challenge) (if(bluff) "质疑成功 " else "质疑失败 ") else "")+
            title(card)+(if(n>0) " · 玩家${victim+1}摸 $n 张" else "")
        next(if(n>0 || (card<52 && card%13==10) || reverse) 1-victim else victim)
    }
    fun act(p:Int,version:Int,cmd:String):Boolean {
        if(winner>=0 || version!=rev || p !in 0..1) return false
        val hand=hands[p]
        when {
            cmd=="call" && (hand.size==1 || (hand.size==2 && turn==p)) && !called[p] -> {
                called[p]=true
                if(exposed==p) exposed=-1
                note="玩家${p+1} · PULSE！"
            }
            cmd=="catch" && exposed==1-p -> { draw(1-p,2); note="漏喊 PULSE · 罚摸 2 张" }
            turn!=p -> return false
            cmd=="accept" && pending>=0 -> settle()
            cmd=="challenge" && pending==53 -> settle(challenge=true)
            cmd=="pass" && drawn>=0 -> next(1-p)
            cmd=="draw" && pending<0 && drawn<0 -> {
                draw(p,1)
                drawn=hand.lastIndex
                note="玩家${p+1}摸牌"
                if(!legal(hand.last(),top,suit,false)) next(1-p) else deadline=now()+5000
            }
            cmd.startsWith("p") -> {
                val i=cmd.drop(1).substringBefore(".").toIntOrNull() ?: return false
                val c=hand.getOrNull(i) ?: return false
                val choice=cmd.substringAfter(".","").toIntOrNull()
                if((drawn>=0 && drawn!=i) || !legal(c,top,suit,pending>=0)) return false
                if(c>=52 && (choice==null || choice !in 0..3)) return false
                if(debt>=8 && c<52 && c%13==12) return false
                bluff=c==53 && hand.any { it<52 && it/13==suit }
                hand.removeAt(i)
                played[p]=c; stamp[p]=rev+1
                exposed=if(hand.size==1 && !called[p]) p else -1
                called[p]=false
                used.add(top); top=c; suit=if(c>=52) choice!! else c/13
                note="玩家${p+1}打出 "+title(c)
                when {
                    c<52 && c%13==11 && pending>=0 -> settle(reverse=true)
                    duration(c)==0 -> {
                        if(c==52 || c%13==0) emit(p,c)
                        next(if(c<52 && c%13==11) p else 1-p)
                    }
                    else -> {
                        pending=c; turn=1-p; drawn=-1
                        debt+=when { c==53 -> 4; c%13==12 -> 2; else -> 0 }
                        deadline=now()+3000
                        if(hand.isEmpty() && c!=53) settle()
                    }
                }
            }
            else -> return false
        }
        rev++
        return true
    }
    fun tick() {
        if(winner<0 && now()>=deadline) {
            if(pending>=0) settle() else {
                if(drawn<0) draw(turn,1)
                note="回合结束"; next(1-turn)
            }
            rev++
        }
    }
    fun view(p:Int)=listOf(rev,turn,top,suit,pending,debt,winner,drawn,exposed,
        event,target,effect,color,deck.size,hands[1-p].size,
        hands[p].map { (65+it).toChar() }.joinToString(""),note,
        ((deadline-now()+999)/1000).coerceIn(0,20),called[p],played[0],played[1],stamp[0],stamp[1]).joinToString("|")
}
