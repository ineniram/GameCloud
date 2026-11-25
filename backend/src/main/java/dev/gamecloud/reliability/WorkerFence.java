package dev.gamecloud.reliability;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Aspect
@Component
class WorkerFence {
    private final ClaimStore claims;
    private final TransactionTemplate transactions;

    WorkerFence(ClaimStore claims, TransactionTemplate transactions) {
        this.claims = claims;
        this.transactions = transactions;
    }

    @Around("execution(* dev.gamecloud.repository.ServerRepository.update(..)) || "
            + "execution(* dev.gamecloud.repository.ServerRepository.recordRetry(..)) || "
            + "execution(* dev.gamecloud.repository.ServerRepository.completeReplacement(..)) || "
            + "execution(* dev.gamecloud.repository.ServerRepository.recover*(..)) || "
            + "execution(* dev.gamecloud.world.WorldRepository.insert(..)) || "
            + "execution(* dev.gamecloud.world.WorldRepository.change*(..)) || "
            + "execution(* dev.gamecloud.world.WorldRepository.queueRestore(..)) || "
            + "execution(* dev.gamecloud.world.WorldRepository.prepared(..)) || "
            + "execution(void dev.gamecloud.world.WorldRepository.schedule(..)) || "
            + "execution(void dev.gamecloud.operations.OperationStore.*(..)) || execution(void dev.gamecloud.reliability.RecoveryStore.*(..))")
    Object mutation(ProceedingJoinPoint method) throws Throwable {
        var context = WorkerContext.CURRENT.get();
        if (context == null) return method.proceed();
        return transactions.execute(status -> {
            context.checkConnection();
            claims.guard(context.server, context.token, true);
            try { return method.proceed(); }
            catch (RuntimeException | Error ex) { throw ex; }
            catch (Throwable ex) { throw new IllegalStateException("Worker metadata mutation failed.", ex); }
        });
    }

    @Around("execution(* dev.gamecloud.infrastructure.DockerProvider.start(..)) || "
            + "execution(* dev.gamecloud.infrastructure.DockerProvider.stop(..)) || "
            + "execution(* dev.gamecloud.infrastructure.DockerProvider.delete(..)) || "
            + "execution(* dev.gamecloud.infrastructure.aws.AwsProvider.start(..)) || "
            + "execution(* dev.gamecloud.infrastructure.aws.AwsProvider.stop(..)) || "
            + "execution(* dev.gamecloud.infrastructure.aws.AwsProvider.delete(..)) || "
            + "execution(* dev.gamecloud.infrastructure.DockerWorldBridge.capture(..)) || "
            + "execution(* dev.gamecloud.infrastructure.DockerWorldBridge.restore(..)) || "
            + "execution(* dev.gamecloud.infrastructure.DockerWorldBridge.*Admission(..)) || "
            + "execution(* dev.gamecloud.world.AwsWorldBridge.capture(..)) || "
            + "execution(* dev.gamecloud.world.AwsWorldBridge.restore(..)) || "
            + "execution(* dev.gamecloud.world.AwsWorldBridge.startGame(..)) || "
            + "execution(* dev.gamecloud.world.AwsWorldBridge.*Admission(..)) || "
            + "execution(* dev.gamecloud.world.BackupStorage+.put(..)) || "
            + "execution(* dev.gamecloud.world.BackupStorage+.delete(..))")
    Object external(ProceedingJoinPoint method) throws Throwable {
        var context = WorkerContext.CURRENT.get();
        if (context != null) {
            context.checkConnection();
            claims.guard(context.server, context.token, false);
        }
        return method.proceed();
    }
}
